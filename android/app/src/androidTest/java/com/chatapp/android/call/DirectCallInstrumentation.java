package com.chatapp.android.call;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Chronometer;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;
import com.chatapp.android.MainActivity;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.SecureSessionStore;
import org.webrtc.PeerConnection;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class DirectCallInstrumentation {
    private static final String PEER_NAME = "Người gọi thử";
    private static final CallScreen.Actions NO_OP_ACTIONS = new CallScreen.Actions() {
        @Override public void accept() { }
        @Override public void end() { }
        @Override public void speaker() { }
        @Override public void microphone() { }
    };

    private DirectCallInstrumentation() {}

    public static String verifyRelayCandidate(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        SecureSessionStore sessions = new SecureSessionStore(app);
        Session session = sessions.readOrNull();
        require(session != null, "Sign in on this device before checking the backend TURN configuration.");
        ApiClient api = new ApiClient(app, sessions);
        List<Models.CallIceServer> configuration;
        try {
            CompletableFuture<List<Models.CallIceServer>> ice = new CompletableFuture<>();
            api.callIceConfiguration(session.userId().toString(), new ApiClient.Callback<>() {
                @Override public void onSuccess(List<Models.CallIceServer> value) { ice.complete(value); }
                @Override public void onFailure(ApiClient.ApiFailure failure) { ice.completeExceptionally(failure); }
            });
            configuration = ice.get(15, TimeUnit.SECONDS);
        } finally {
            api.close();
        }
        long turnUrls = configuration.stream().flatMap(item -> item.urls().stream())
                .filter(url -> url.startsWith("turn:") || url.startsWith("turns:")).count();
        require(turnUrls > 0, "The authenticated ICE configuration contains no TURN URL.");

        CompletableFuture<CallSignal> gathered = new CompletableFuture<>();
        AtomicReference<WebRtcCall> connection = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> {
                WebRtcCall call = WebRtcCall.create(app, configuration, null, null, new WebRtcCall.Listener() {
                    @Override public void onLocalSignal(CallSignal signal) { gathered.complete(signal); }
                    @Override public void onConnectionState(PeerConnection.PeerConnectionState state) { }
                    @Override public void onMediaFailure(String phase) {
                        gathered.completeExceptionally(new AssertionError(phase));
                    }
                });
                connection.set(call);
                call.setMuted(true);
                call.offer();
            });
            CallSignal signal = gathered.get(14, TimeUnit.SECONDS);
            long relayed = signal.candidates().stream().filter(candidate -> candidate.sdp.contains(" typ relay ")).count();
            String summary = "TURN URLs: " + turnUrls + ", ICE candidates: " + signal.candidates().size()
                    + ", relay candidates: " + relayed;
            require(relayed > 0, summary);
            return summary;
        } finally {
            test.runOnMainSync(() -> {
                WebRtcCall call = connection.get();
                if (call != null) call.close();
            });
        }
    }

    public static void run(Instrumentation instrumentation) throws Exception {
        UUID callerDevice = UUID.randomUUID(), calleeDevice = UUID.randomUUID();
        DirectCallCrypto.Binding binding = new DirectCallCrypto.Binding(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Models.CallMedia.AUDIO);
        byte[] chatKey = MessageCrypto.newConversationKey();
        try {
            String signal = "v=0\r\na=fingerprint:sha-256 test fingerprint\r\n";
            String sealed = DirectCallCrypto.seal(binding, DirectCallCrypto.Signal.OFFER, callerDevice, signal, chatKey);
            require(signal.equals(DirectCallCrypto.open(binding, DirectCallCrypto.Signal.OFFER, callerDevice, sealed, chatKey)),
                    "The encrypted offer did not open.");
            reject(() -> DirectCallCrypto.open(binding, DirectCallCrypto.Signal.ANSWER, callerDevice, sealed, chatKey));
            reject(() -> DirectCallCrypto.open(binding, DirectCallCrypto.Signal.OFFER, calleeDevice, sealed, chatKey));
            DirectCallCrypto.Binding redirected = new DirectCallCrypto.Binding(UUID.randomUUID(), binding.conversationId(),
                    binding.keyId(), binding.caller(), binding.callee(), Models.CallMedia.VIDEO);
            reject(() -> DirectCallCrypto.open(redirected, DirectCallCrypto.Signal.OFFER, callerDevice, sealed, chatKey));
            verifyIncomingOffer(instrumentation, binding, callerDevice, calleeDevice, chatKey, signal);
            verifyIncomingNotification(instrumentation.getTargetContext(), calleeDevice);
            verifyNativePeers(instrumentation, binding, chatKey, callerDevice, calleeDevice);
            verifyCallLayouts(instrumentation);
        } finally {
            Arrays.fill(chatKey, (byte) 0);
        }
    }

    private static void verifyIncomingOffer(Instrumentation test, DirectCallCrypto.Binding binding,
            UUID callerDevice, UUID calleeDevice, byte[] chatKey, String sdp) throws Exception {
        CallSignal signal = new CallSignal(sdp, List.of());
        String offer = DirectCallCrypto.seal(binding, DirectCallCrypto.Signal.OFFER, callerDevice, signal.encode(), chatKey);
        long expiresAt = System.currentTimeMillis() + 45_000;
        Models.DirectCall invitation = new Models.DirectCall(binding.callId(), binding.conversationId(), binding.keyId(),
                binding.caller(), binding.callee(), callerDevice, calleeDevice, PEER_NAME, binding.media(),
                Models.CallState.RINGING, offer, null, false, expiresAt);
        require(CallSignal.openOffer(invitation, chatKey).equals(signal), "The incoming offer must be authenticated before being shown.");
        Models.DirectCall wrongSender = new Models.DirectCall(binding.callId(), binding.conversationId(), binding.keyId(),
                binding.caller(), binding.callee(), UUID.randomUUID(), calleeDevice, PEER_NAME, binding.media(),
                Models.CallState.RINGING, offer, null, false, expiresAt);
        reject(() -> CallSignal.openOffer(wrongSender, chatKey));
        require(IncomingCallWorker.receivePush(test.getTargetContext(), Map.of(
                "event", "call.finished", "callId", binding.callId().toString())), "Call completion push was not handled.");
        require(IncomingCallNotification.wasDismissed(binding.callId()), "Late work must not show a finished call.");
        require(!IncomingCallWorker.receivePush(test.getTargetContext(), Map.of("event", "chat.message")),
                "Call work must leave chat message delivery untouched.");
    }

    private static void verifyIncomingNotification(Context context, UUID device) throws Exception {
        IncomingCallNotification.Alert alert = new IncomingCallNotification.Alert(UUID.randomUUID(),
                UUID.randomUUID(), device, PEER_NAME, Models.CallMedia.AUDIO, System.currentTimeMillis() + 45_000);
        Notification notification = IncomingCallNotification.buildNotification(context, alert, 45_000, true);
        require(notification.getTimeoutAfter() == 45_000, "The alert must time out with its invitation.");
        require((notification.flags & Notification.FLAG_INSISTENT) != 0, "The incoming call must ring until dismissed.");
        require(Notification.CATEGORY_CALL.equals(notification.category), "The incoming alert must be categorized as a call.");
        require(notification.actions != null && notification.actions.length == 2, "Incoming calls must have two actions.");
        PendingIntent answer = Arrays.stream(notification.actions).map(action -> action.actionIntent)
                .filter(PendingIntent::isActivity).findFirst().orElseThrow();
        PendingIntent decline = Arrays.stream(notification.actions).map(action -> action.actionIntent)
                .filter(PendingIntent::isBroadcast).findFirst().orElseThrow();
        require(answer.isImmutable() && decline.isImmutable(), "The call actions must be immutable.");
        require(!answer.equals(notification.contentIntent), "Opening the notification must not answer the call.");
        require(notification.contentIntent.equals(notification.fullScreenIntent),
                "A full-screen alert must open the waiting screen without answering.");
        require(!context.getPackageManager().getActivityInfo(
                new ComponentName(context, IncomingCallNotificationActivity.class), 0).exported,
                "Other apps must not be able to launch the answer activity.");
        require(!context.getPackageManager().getReceiverInfo(
                new ComponentName(context, DeclineCallReceiver.class), 0).exported,
                "Other apps must not be able to decline calls.");
    }

    public static void verifyBackgroundNotification(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        verifyIncomingNotification(context, UUID.randomUUID());
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        require(manager.areNotificationsEnabled(), "Enable notifications on the test device first.");
        String channelId = "direct_call_test_silent";
        UUID callId = UUID.randomUUID();
        String tag = "direct-call-test:" + callId;
        NotificationChannel channel = new NotificationChannel(channelId, "Kiểm thử cuộc gọi", NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        manager.createNotificationChannel(channel);
        try {
            IncomingCallNotification.Alert alert = new IncomingCallNotification.Alert(callId, UUID.randomUUID(),
                    UUID.randomUUID(), PEER_NAME, Models.CallMedia.AUDIO, System.currentTimeMillis() + 5_000);
            Notification notification = Notification.Builder.recoverBuilder(context,
                    IncomingCallNotification.buildNotification(context, alert, 5_000, false)).setChannelId(channelId).build();
            manager.notify(tag, 1, notification);
            long deadline = SystemClock.elapsedRealtime() + 3_000;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (Arrays.stream(manager.getActiveNotifications()).anyMatch(item -> tag.equals(item.getTag()))) return;
                SystemClock.sleep(50);
            }
            throw new AssertionError("Android did not post the incoming notification from the background.");
        } finally {
            manager.cancel(tag, 1);
            manager.deleteNotificationChannel(channelId);
        }
    }

    private static void verifyCallLayouts(Instrumentation test) throws Exception {
        Activity activity = test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        try {
            verifyAudioRouting(test, activity);
            verifyVideoLayout(test, activity, false);
            verifyVideoLayout(test, activity, true);
            verifyVoiceLayout(test, activity);
            verifyRecipientBusy(test, activity);
        } finally {
            test.runOnMainSync(activity::finish);
        }
    }

    private static void verifyAudioRouting(Instrumentation test, Activity activity) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AudioManager manager = activity.getSystemService(AudioManager.class);
        test.runOnMainSync(() -> {
            try (CallAudio audio = new CallAudio(activity, enabled -> { })) {
                List<AudioDeviceInfo> devices = manager.getAvailableCommunicationDevices();
                boolean hasSpeaker = devices.stream().anyMatch(device ->
                        device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
                boolean hasOtherOutput = devices.stream().anyMatch(device ->
                        device.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                                && device.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE);
                if (hasSpeaker) {
                    require(audio.setSpeaker(true) == CallAudio.RouteResult.APPLIED,
                            "Could not select the speaker for call audio.");
                    CallAudio.RouteResult expected = hasOtherOutput
                            ? CallAudio.RouteResult.APPLIED : CallAudio.RouteResult.NO_OUTPUT;
                    require(audio.setSpeaker(false) == expected,
                            "Turning off the speaker did not distinguish a missing call audio output.");
                    if (!hasOtherOutput) require(audio.isSpeakerActive(), "The only available speaker lost its active state.");
                }
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        if (failure.get() != null) throw new AssertionError("Call audio routing regression.", failure.get());
    }

    private static void verifyMicLabel(CallScreen screen, View root) {
        for (boolean muted : new boolean[] {true, false}) {
            screen.microphoneMuted(muted);
            ArrayList<View> captions = new ArrayList<>();
            root.findViewsWithText(captions, "Mic", View.FIND_VIEWS_WITH_TEXT);
            require(captions.stream().anyMatch(view -> view instanceof TextView label
                            && label.isShown() && "Mic".contentEquals(label.getText())),
                    "The visible Mic label changed after toggling mute.");
            require(hasControl(root, muted ? "Bật mic" : "Tắt mic"),
                    "The Mic action was not announced for the current mute state.");
        }
    }

    private static void verifyVideoLayout(Instrumentation test, Activity activity, boolean incoming) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<CallScreen> displayed = new AtomicReference<>();
        CountDownLatch measured = new CountDownLatch(1);
        try {
            test.runOnMainSync(() -> {
                try {
                    CallScreen screen = new CallScreen(activity, PEER_NAME, Models.CallMedia.VIDEO, incoming, NO_OP_ACTIONS);
                    displayed.set(screen);
                    View root = (View) screen.localVideo().getParent();
                    ArrayList<View> names = new ArrayList<>();
                    root.findViewsWithText(names, PEER_NAME, View.FIND_VIEWS_WITH_TEXT);
                    require(names.size() == 1 && ((View) screen.avatar().getParent()).getVisibility() == View.VISIBLE,
                            "The waiting video screen is missing its contact details.");
                    require(screen.localVideo().getVisibility() == View.GONE && screen.remoteVideo().getVisibility() == View.GONE,
                            "The video was visible before acceptance.");
                    if (incoming) {
                        require(hasControl(root, "Chấp nhận") && hasControl(root, "Từ chối"),
                                "The incoming invitation controls are missing.");
                        screen.showInCallControls(false);
                        screen.setStatus("Đang kết nối…");
                        require(screen.localVideo().getVisibility() == View.GONE,
                                "The camera preview opened during answer setup.");
                    } else {
                        require(hasControl(root, "Huỷ cuộc gọi") && hasControl(root, "Loa") && hasControl(root, "Mic"),
                                "The outgoing invitation controls are missing.");
                    }
                    View localVideo = screen.localVideo();
                    localVideo.addOnLayoutChangeListener((view, left, top, right, bottom, l, t, r, b) -> {
                        if (right > left && bottom > top) measured.countDown();
                    });
                    screen.accepted();
                } catch (Throwable error) {
                    failure.set(error);
                    measured.countDown();
                }
            });
            require(measured.await(8, TimeUnit.SECONDS), "The accepted video preview did not lay out.");
            if (failure.get() != null) throw new AssertionError("Waiting video layout regression, incoming=" + incoming, failure.get());
            test.runOnMainSync(() -> {
                try {
                    CallScreen screen = displayed.get();
                    View root = (View) screen.localVideo().getParent();
                    Rect displayBounds = activity.getWindowManager().getCurrentWindowMetrics().getBounds();
                    for (View video : List.of(screen.localVideo(), screen.remoteVideo())) {
                        requireFullVideo(video);
                        int[] position = new int[2];
                        video.getLocationOnScreen(position);
                        Rect videoBounds = new Rect(position[0], position[1],
                                position[0] + video.getWidth(), position[1] + video.getHeight());
                        require(displayBounds.equals(videoBounds),
                                "Video was inset from the window edges: " + videoBounds + " vs " + displayBounds);
                    }
                    screen.connected();
                    screen.setStatus("Đang kết nối lại…");
                    require(hasControl(root, "Kết thúc") && hasControl(root, "Loa") && hasControl(root, "Mic"),
                            "The accepted video controls are missing.");
                    verifyMicLabel(screen, root);
                    require(!screen.avatar().isShown() && visibleTextCount(root) == 3,
                            "The accepted video shows the avatar, name, timer, or status above the three controls.");
                    screen.showRemoteVideo();
                    FrameLayout.LayoutParams preview = (FrameLayout.LayoutParams) screen.localVideo().getLayoutParams();
                    require(preview.width > 0 && preview.height > 0 && preview.gravity == (Gravity.TOP | Gravity.END),
                            "The local video is not positioned in the upper-right corner.");
                    requireFullVideo(screen.remoteVideo());
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            if (failure.get() != null) throw new AssertionError("Accepted video layout regression, incoming=" + incoming, failure.get());
        } finally {
            test.runOnMainSync(() -> {
                if (displayed.get() != null) displayed.get().close();
            });
        }
    }

    private static void verifyVoiceLayout(Instrumentation test, Activity activity) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            CallScreen screen = new CallScreen(activity, PEER_NAME, Models.CallMedia.AUDIO, false, NO_OP_ACTIONS);
            try {
                screen.accepted();
                screen.connected();
                View root = screen.avatar().getRootView();
                require(hasVisibleChronometer(root) && hasControl(root, "Kết thúc"),
                        "The connected voice call lost its elapsed timer or hang-up button.");
                verifyMicLabel(screen, root);
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                screen.close();
            }
        });
        if (failure.get() != null) throw new AssertionError("Voice layout regression.", failure.get());
    }

    private static boolean hasVisibleChronometer(View view) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof Chronometer) return true;
        if (view instanceof ViewGroup parent) {
            for (int child = 0; child < parent.getChildCount(); child++) {
                if (hasVisibleChronometer(parent.getChildAt(child))) return true;
            }
        }
        return false;
    }

    private static void verifyRecipientBusy(Instrumentation test, Activity activity) throws Exception {
        AtomicReference<CallScreen> displayed = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch laidOut = new CountDownLatch(1);
        CountDownLatch dismissed = new CountDownLatch(1);
        try {
            test.runOnMainSync(() -> {
                try {
                    View avatar = new View(activity);
                    avatar.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> laidOut.countDown());
                    CallScreen screen = CallScreen.showRecipientBusy(activity, "Người nhận thử", avatar);
                    displayed.set(screen);
                    screen.onDismiss(dismissed::countDown);
                    require(screen.localVideo() == null && screen.remoteVideo() == null,
                            "The busy screen created a camera or video view.");
                } catch (Throwable error) {
                    failure.set(error);
                    laidOut.countDown();
                }
            });
            require(laidOut.await(8, TimeUnit.SECONDS), "The busy screen did not lay out.");
            if (failure.get() != null) throw new AssertionError("Busy screen did not open.", failure.get());
            test.runOnMainSync(() -> {
                try {
                    View avatar = displayed.get().avatar();
                    View root = avatar.getRootView();
                    ArrayList<View> titles = new ArrayList<>();
                    root.findViewsWithText(titles, "Người nhận đang bận", View.FIND_VIEWS_WITH_TEXT);
                    ArrayList<View> names = new ArrayList<>();
                    root.findViewsWithText(names, "Người nhận thử", View.FIND_VIEWS_WITH_TEXT);
                    require(titles.size() == 1 && names.size() == 1 && avatar.isShown()
                                    && "Người nhận thử".contentEquals(avatar.getContentDescription())
                                    && names.get(0).getTop() < titles.get(0).getTop(),
                            "The busy screen did not show the recipient above their busy status.");
                    View close = findControl(root, "Đóng");
                    require(close instanceof ImageButton button && button.getDrawable() != null && close.getHeight() == close.getWidth(),
                            "The busy screen is missing its round close button.");
                    require(close.getBackground() instanceof RippleDrawable ripple
                                    && ripple.getDrawable(0) instanceof GradientDrawable circle
                                    && circle.getColor().getDefaultColor() == Color.rgb(20, 57, 45),
                            "The busy screen did not reuse the microphone/speaker button color.");
                    require(!hasControl(root, "Mic") && !hasControl(root, "Loa"), "The busy screen retained call controls.");
                    require(close.performClick(), "The close button did not handle a tap.");
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            if (failure.get() != null) throw new AssertionError("Busy screen regression.", failure.get());
            require(dismissed.await(3, TimeUnit.SECONDS), "The close button did not dismiss the busy screen.");
        } finally {
            test.runOnMainSync(() -> {
                if (displayed.get() != null) displayed.get().close();
            });
        }
    }

    private static int visibleTextCount(View view) {
        if (view.getVisibility() != View.VISIBLE) return 0;
        if (view instanceof TextView) return 1;
        int count = 0;
        if (view instanceof ViewGroup parent) {
            for (int child = 0; child < parent.getChildCount(); child++) {
                count += visibleTextCount(parent.getChildAt(child));
            }
        }
        return count;
    }

    private static void requireFullVideo(View view) {
        ViewGroup.LayoutParams layout = view.getLayoutParams();
        require(layout.width == ViewGroup.LayoutParams.MATCH_PARENT && layout.height == ViewGroup.LayoutParams.MATCH_PARENT,
                "The primary video does not fill the call screen.");
    }

    private static boolean hasControl(View view, String label) {
        return findControl(view, label) != null;
    }

    private static View findControl(View view, String label) {
        if (label.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) return view;
        if (view instanceof ViewGroup parent) {
            for (int child = 0; child < parent.getChildCount(); child++) {
                View found = findControl(parent.getChildAt(child), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void verifyNativePeers(Instrumentation test, DirectCallCrypto.Binding binding,
            byte[] key, UUID callerDevice, UUID calleeDevice) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        WebRtcCall[] peers = new WebRtcCall[2];
        boolean[] connected = new boolean[2];
        int[] candidates = {-1, -1};
        try {
            test.runOnMainSync(() -> {
                try {
                    for (int index = 0; index < peers.length; index++) {
                        final int peer = index;
                        peers[peer] = WebRtcCall.create(test.getTargetContext(), List.of(), null, null, new WebRtcCall.Listener() {
                            @Override public void onLocalSignal(CallSignal signal) {
                                try {
                                    candidates[peer] = signal.candidates().size();
                                    boolean offer = peer == 0;
                                    UUID device = offer ? callerDevice : calleeDevice;
                                    DirectCallCrypto.Signal role = offer ? DirectCallCrypto.Signal.OFFER : DirectCallCrypto.Signal.ANSWER;
                                    String sealed = DirectCallCrypto.seal(binding, role, device, signal.encode(), key);
                                    CallSignal remote = CallSignal.decode(DirectCallCrypto.open(binding, role, device, sealed, key));
                                    if (offer) peers[1].answer(remote);
                                    else peers[0].applyAnswer(remote);
                                } catch (Exception error) {
                                    failure.compareAndSet(null, error);
                                    done.countDown();
                                }
                            }
                            @Override public void onConnectionState(PeerConnection.PeerConnectionState state) {
                                if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                                    connected[peer] = true;
                                    if (connected[0] && connected[1]) done.countDown();
                                } else if (state == PeerConnection.PeerConnectionState.FAILED) {
                                    onMediaFailure("Native peer could not connect. ICE counts " + Arrays.toString(candidates));
                                }
                            }
                            @Override public void onMediaFailure(String phase) {
                                failure.compareAndSet(null, new AssertionError(phase));
                                done.countDown();
                            }
                        });
                        peers[peer].setMuted(true);
                    }
                    peers[0].offer();
                } catch (RuntimeException | LinkageError error) {
                    failure.compareAndSet(null, error);
                    done.countDown();
                }
            });
            require(done.await(32, TimeUnit.SECONDS), "The local WebRTC peers did not connect. ICE counts " + Arrays.toString(candidates));
            if (failure.get() != null) throw new AssertionError("Native call failed.", failure.get());
            require(connected[0] && connected[1], "One native peer did not connect.");
        } finally {
            test.runOnMainSync(() -> {
                for (WebRtcCall peer : peers) if (peer != null) peer.close();
            });
        }
    }

    private static void reject(CryptoOperation operation) throws Exception {
        try {
            operation.run();
        } catch (GeneralSecurityException expected) {
            return;
        }
        throw new AssertionError("A call signal opened under the wrong binding.");
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private interface CryptoOperation { void run() throws Exception; }
}
