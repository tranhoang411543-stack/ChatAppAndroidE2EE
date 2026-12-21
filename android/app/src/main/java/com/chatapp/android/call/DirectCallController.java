package com.chatapp.android.call;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.Ringtone;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;

import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;

import org.webrtc.PeerConnection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Coordinates one foreground call, from authenticated offer through media cleanup. */
public final class DirectCallController {
    public static final int PERMISSION_REQUEST = 231;
    private static final long RINGING_POLL_MS = 3_000L;
    private static final long ACTIVE_POLL_MS = 9_000L;
    private static final long INCOMING_RECONCILE_MS = 15_000L;
    private static final long LOST_SIGNAL_MS = 27_000L;

    private final Activity activity;
    private final ApiClient api;
    private final ConversationKeyManager keys;
    private final Consumer<String> toast;
    private final BiConsumer<ApiClient.ApiFailure, String> failureFeedback;
    private final BiConsumer<String, UUID> historyChanged;
    private final BiFunction<UUID, String, View> peerAvatar;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::poll;
    private Session session;
    private DeviceIdentityManager.DeviceIdentity identity;
    private Call call;
    private CallScreen recipientBusyScreen;
    private Call permissionOwner;
    private boolean foreground;
    private boolean realtime;
    private boolean incomingInFlight;
    private boolean incomingRefreshRequested;
    private UUID notificationCallId;
    private boolean notificationAutoAnswer;
    private Runnable notificationScreenClosed;
    private int foregroundGeneration;

    public DirectCallController(Activity activity, ApiClient api, ConversationKeyManager keys, Consumer<String> toast,
            BiConsumer<ApiClient.ApiFailure, String> failureFeedback, BiConsumer<String, UUID> historyChanged,
            BiFunction<UUID, String, View> peerAvatar) {
        this.activity = activity;
        this.api = api;
        this.keys = keys;
        this.toast = toast;
        this.failureFeedback = failureFeedback;
        this.historyChanged = historyChanged;
        this.peerAvatar = peerAvatar;
    }

    public void foreground(Session session, DeviceIdentityManager.DeviceIdentity identity, boolean realtime) {
        this.foreground = true;
        this.realtime = realtime;
        this.session = session;
        this.identity = identity;
        if (call != null && !authenticated(call.session)) close(call, false, null);
        if (call != null && call.permissionResultPending) {
            call.permissionResultPending = false;
            applyPermissionResult(call);
        }
        schedulePoll(0);
    }

    public void stop() {
        suspend(false);
    }

    public void background() {
        suspend(true);
    }

    private void suspend(boolean allowPermissionPrompt) {
        foreground = false;
        realtime = false;
        foregroundGeneration++;
        incomingInFlight = false;
        incomingRefreshRequested = false;
        main.removeCallbacks(poll);
        closeRecipientBusyScreen();
        if (call != null) {
            if (allowPermissionPrompt && permissionOwner == call && call.mediaConnection == null) stopRinging(call);
            else close(call, call.outgoing() || call.accepting || call.active, null);
        }
        session = null;
        identity = null;
    }

    public void changed(String eventId) {
        if (!foreground || eventId == null) return;
        if (call == null) {
            if (incomingInFlight) incomingRefreshRequested = true;
            else schedulePoll(0);
        } else if (eventId.equals(call.id.toString()) && call.serverKnown) schedulePoll(0);
    }

    public void start(Models.Conversation target, UUID peerUserId, String peerName, Models.CallMedia media,
            Session activeSession, DeviceIdentityManager.DeviceIdentity activeIdentity) {
        if (!foreground || !authenticated(activeSession) || activeIdentity == null || peerUserId == null ||
                !"DIRECT".equals(target.type)) return;
        if (call != null) {
            toast.accept("Bạn đang có cuộc gọi.");
            return;
        }
        Call outgoing = new Call(UUID.randomUUID(), target.id, activeSession, activeIdentity, peerUserId, peerName, media, target);
        call = outgoing;
        outgoing.screen = createScreen(outgoing);
        ensurePermissions(outgoing);
    }

    void openNotificationCall(UUID callId, boolean answer, Runnable onClose) {
        notificationCallId = callId;
        notificationAutoAnswer = answer;
        notificationScreenClosed = onClose;
    }

    void answerFromNotification(UUID callId) {
        if (!callId.equals(notificationCallId)) return;
        if (call == null) notificationAutoAnswer = true;
        else acceptIncoming(call);
    }

    public void permissionsResult() {
        Call requested = permissionOwner;
        permissionOwner = null;
        if (requested != null && call == requested && !foreground) {
            requested.permissionResultPending = true;
            return;
        }
        applyPermissionResult(requested);
    }

    private void applyPermissionResult(Call requested) {
        if (!current(requested)) return;
        if (missingPermissions(requested.media).isEmpty()) {
            beginMedia(requested);
        } else if (requested.outgoing()) {
            close(requested, false, permissionMessage(requested.media));
        } else {
            requested.accepting = false;
            requested.screen.setAnswerEnabled(true);
            toast.accept(permissionMessage(requested.media));
        }
    }

    private void ensurePermissions(Call target) {
        List<String> missing = missingPermissions(target.media);
        if (missing.isEmpty()) {
            beginMedia(target);
        } else if (permissionOwner == null) {
            permissionOwner = target;
            activity.requestPermissions(missing.toArray(new String[0]), PERMISSION_REQUEST);
        } else {
            close(target, target.serverKnown, "Hãy hoàn tất yêu cầu cấp quyền trước.");
        }
    }

    private List<String> missingPermissions(Models.CallMedia media) {
        List<String> missing = new ArrayList<>(2);
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (media == Models.CallMedia.VIDEO &&
                activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA);
        }
        return missing;
    }

    private static String permissionMessage(Models.CallMedia media) {
        return media == Models.CallMedia.VIDEO ? "Cần quyền mic và camera để gọi video." : "Cần quyền mic để gọi thoại.";
    }

    private CallScreen createScreen(Call target) {
        closeRecipientBusyScreen();
        CallScreen screen = new CallScreen(activity, target.peerName, target.media, !target.outgoing(), new CallScreen.Actions() {
            @Override public void accept() { acceptIncoming(target); }
            @Override public void end() {
                if (call != target) return;
                boolean cancelledBeforeRinging = target.outgoing() && !target.offerSubmitted;
                String feedback = target.active ? "Đã kết thúc cuộc gọi."
                        : target.outgoing() ? "Đã huỷ cuộc gọi." : "Đã từ chối cuộc gọi.";
                close(target, true, feedback, false);
                if (cancelledBeforeRinging) saveEarlyCancellation(target);
            }
            @Override public void speaker() {
                if (!current(target)) return;
                boolean enabled = !target.speaker;
                if (target.audio != null) {
                    CallAudio.RouteResult result = target.audio.setSpeaker(enabled);
                    if (result != CallAudio.RouteResult.APPLIED) {
                        showSpeakerState(target, target.audio.isSpeakerActive());
                        if (enabled) toast.accept("Không thể bật loa ngoài.");
                        else if (result == CallAudio.RouteResult.NO_OUTPUT) {
                            toast.accept("Thiết bị không có đầu ra âm thanh khác.");
                        } else toast.accept("Không thể chuyển sang loa thoại hoặc tai nghe.");
                        return;
                    }
                }
                showSpeakerState(target, enabled);
            }
            @Override public void microphone() {
                if (!current(target)) return;
                target.muted = !target.muted;
                if (target.mediaConnection != null) target.mediaConnection.setMuted(target.muted);
                target.screen.microphoneMuted(target.muted);
            }
        });
        screen.speakerSelected(target.speaker);
        screen.microphoneMuted(false);
        return screen;
    }

    private void acceptIncoming(Call target) {
        if (!current(target) || target.accepting || target.active) return;
        target.accepting = true;
        target.screen.setAnswerEnabled(false);
        ensurePermissions(target);
    }

    private void beginMedia(Call target) {
        if (!current(target)) return;
        if (target.outgoing()) {
            if (!prepareMedia(target)) return;
            keys.ensureCurrent(target.conversation, target.session.userId(), target.identity, new ApiClient.Callback<>() {
                @Override public void onSuccess(ConversationKeyManager.WriteKey key) {
                    UUID id = key.keyId();
                    key.close();
                    if (!current(target)) return;
                    target.binding = new DirectCallCrypto.Binding(target.id, target.conversationId, id,
                            target.session.userId(), target.peer, target.media);
                    loadIce(target);
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) { fail(target, failure); }
            });
        } else {
            IncomingCallNotification.dismiss(activity, target.id);
            api.refreshDirectCall(target.id, target.accountId(), false, new ApiClient.Callback<>() {
                @Override public void onSuccess(Models.DirectCall refreshed) {
                    if (!current(target)) return;
                    applySnapshot(target, refreshed);
                    if (!current(target)) return;
                    stopRinging(target);
                    target.screen.showInCallControls(false);
                    target.screen.speakerSelected(target.speaker);
                    target.screen.microphoneMuted(target.muted);
                    target.screen.setStatus("Đang kết nối…");
                    if (prepareMedia(target)) loadIce(target);
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) { fail(target, failure); }
            });
        }
    }

    private boolean prepareMedia(Call target) {
        try {
            target.audio = new CallAudio(activity, enabled -> {
                if (current(target)) showSpeakerState(target, enabled);
            });
            boolean speakerActive = target.audio.isSpeakerActive();
            if ((target.speaker || speakerActive)
                    && target.audio.setSpeaker(target.speaker) != CallAudio.RouteResult.APPLIED) {
                showSpeakerState(target, speakerActive);
            }
            target.mediaConnection = WebRtcCall.prepare(activity.getApplicationContext(),
                    target.screen.localVideo(), target.screen.remoteVideo(), new WebRtcCall.Listener() {
                        @Override public void onLocalSignal(CallSignal signal) { sendLocalSignal(target, signal); }
                        @Override public void onConnectionState(PeerConnection.PeerConnectionState state) {
                            connectivity(target, state);
                        }
                        @Override public void onRemoteVideoReady() {
                            if (!current(target)) return;
                            target.remoteVideoReady = true;
                            if (target.active) target.screen.showRemoteVideo();
                        }
                        @Override public void onMediaFailure(String phase) {
                            if (current(target)) close(target, true, "Không thể thiết lập âm thanh hoặc video.");
                        }
                    });
            target.mediaConnection.setMuted(target.muted);
            return true;
        } catch (RuntimeException | LinkageError mediaUnavailable) {
            close(target, true, "Không thể mở mic hoặc camera cho cuộc gọi.");
            return false;
        }
    }

    private void showSpeakerState(Call target, boolean enabled) {
        target.speaker = enabled;
        target.screen.speakerSelected(enabled);
    }

    private void loadIce(Call target) {
        api.callIceConfiguration(target.accountId(), new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.CallIceServer> configuration) {
                if (!current(target)) return;
                try {
                    target.mediaConnection.configurePeer(configuration);
                    if (target.outgoing()) target.mediaConnection.offer();
                    else {
                        target.mediaConnection.answer(target.remoteOffer);
                        target.remoteOffer = null;
                    }
                } catch (RuntimeException | LinkageError mediaUnavailable) {
                    close(target, true, "Không thể thiết lập âm thanh hoặc video.");
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { fail(target, failure); }
        });
    }

    private void sendLocalSignal(Call target, CallSignal description) {
        if (!current(target)) return;
        keys.keyForId(target.conversationId, target.binding.keyId(), target.identity, new ApiClient.Callback<>() {
            @Override public void onSuccess(byte[] key) {
                try {
                    if (!current(target)) return;
                    DirectCallCrypto.Signal signal = target.outgoing() ? DirectCallCrypto.Signal.OFFER : DirectCallCrypto.Signal.ANSWER;
                    String sealed = DirectCallCrypto.seal(target.binding, signal, target.session.deviceId(), description.encode(), key);
                    ApiClient.Callback<Models.DirectCall> callback = new ApiClient.Callback<>() {
                        @Override public void onSuccess(Models.DirectCall updated) {
                            if (!current(target)) {
                                if (target.outgoing()) endRemote(target.id, target.conversationId, target.accountId(),
                                        target.everConnected, target.failed);
                                return;
                            }
                            target.serverKnown = true;
                            applySnapshot(target, updated);
                            if (current(target)) schedulePoll(RINGING_POLL_MS);
                        }
                        @Override public void onFailure(ApiClient.ApiFailure failure) { fail(target, failure); }
                    };
                    if (target.outgoing()) {
                        target.offerSubmitted = true;
                        api.startDirectCall(target.id, target.conversationId, target.binding.keyId(), target.media, sealed,
                                target.accountId(), callback);
                    } else {
                        api.answerDirectCall(target.id, sealed, target.accountId(), callback);
                    }
                } catch (Exception invalid) {
                    close(target, true, "Không thể mã hóa tín hiệu cuộc gọi.");
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { fail(target, failure); }
        });
    }

    private void poll() {
        if (!foreground) return;
        if (call != null) {
            if (call.serverKnown) refresh(call);
            return;
        }
        discoverIncoming();
        if (session != null && identity != null) {
            schedulePoll(realtime ? INCOMING_RECONCILE_MS : ACTIVE_POLL_MS);
        }
    }

    private void discoverIncoming() {
        Session viewer = session;
        DeviceIdentityManager.DeviceIdentity device = identity;
        if (incomingInFlight || viewer == null || device == null || !authenticated(viewer)) return;
        int generation = foregroundGeneration;
        incomingInFlight = true;
        api.incomingDirectCall(viewer.userId().toString(), new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.DirectCall invitation) {
                if (generation != foregroundGeneration) return;
                if (!foreground || call != null || !authenticated(viewer)) {
                    finishIncomingLookup(generation);
                    return;
                }
                if (invitation == null || !invitation.isRingingFor(viewer)
                        || (notificationCallId != null && !notificationCallId.equals(invitation.id()))
                        || IncomingCallNotification.wasDismissed(invitation.id())) {
                    dismissNotificationCall();
                    finishIncomingLookup(generation);
                    finishNotificationScreen("Cuộc gọi này đã kết thúc.");
                    return;
                }
                verifyIncoming(invitation, viewer, device, generation);
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (generation != foregroundGeneration) return;
                finishIncomingLookup(generation);
                if (authenticated(viewer)) finishNotificationScreen("Không thể mở cuộc gọi đến.");
            }
        });
    }

    private void verifyIncoming(Models.DirectCall invitation, Session viewer,
            DeviceIdentityManager.DeviceIdentity device, int generation) {
        keys.keyForId(invitation.conversationId(), invitation.keyId(), device, new ApiClient.Callback<>() {
            @Override public void onSuccess(byte[] key) {
                try {
                    if (generation != foregroundGeneration || !foreground || call != null || !authenticated(viewer)) return;
                    if (IncomingCallNotification.wasDismissed(invitation.id())) {
                        finishNotificationScreen("Cuộc gọi này đã kết thúc.");
                        return;
                    }
                    CallSignal signal = CallSignal.openOffer(invitation, key);
                    Call incoming = new Call(invitation.id(), invitation.conversationId(), viewer, device, invitation.callerUserId(),
                            invitation.callerName(), invitation.media(), null);
                    incoming.binding = DirectCallCrypto.Binding.forInvitation(invitation);
                    incoming.remoteOffer = signal;
                    incoming.peerDevice = invitation.callerDeviceId();
                    incoming.serverKnown = true;
                    incoming.lastSignalAt = SystemClock.elapsedRealtime();
                    call = incoming;
                    incoming.screen = createScreen(incoming);
                    IncomingCallNotification.rememberVerified(activity, invitation);
                    if (notificationAutoAnswer) {
                        notificationAutoAnswer = false;
                        acceptIncoming(incoming);
                    } else {
                        try { incoming.ringtone = CallAudio.ring(activity); } catch (RuntimeException ignored) { }
                    }
                    schedulePoll(0);
                } catch (Exception invalidSignal) {
                    if (call != null && call.id.equals(invitation.id())) {
                        close(call, true, "Không thể mở cuộc gọi đến.");
                    } else {
                        dismissNotificationCall();
                        endRemote(invitation.id(), invitation.conversationId(), viewer.userId().toString(), false, true);
                        toast.accept("Không thể xác minh cuộc gọi đến.");
                        finishNotificationScreen(null);
                    }
                } finally {
                    finishIncomingLookup(generation);
                    Arrays.fill(key, (byte) 0);
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (generation != foregroundGeneration) return;
                finishIncomingLookup(generation);
                if (foreground && authenticated(viewer)) {
                    dismissNotificationCall();
                    endRemote(invitation.id(), invitation.conversationId(), viewer.userId().toString(), false, true);
                    failureFeedback.accept(failure, "Không thể xác minh cuộc gọi đến.");
                    finishNotificationScreen(null);
                }
            }
        });
    }

    private void dismissNotificationCall() {
        if (notificationCallId != null) IncomingCallNotification.dismiss(activity, notificationCallId);
    }

    private void finishNotificationScreen(String message) {
        if (notificationScreenClosed == null || activity.isFinishing()) return;
        if (message != null) toast.accept(message);
        notificationScreenClosed.run();
    }

    private void finishIncomingLookup(int generation) {
        if (generation != foregroundGeneration) return;
        incomingInFlight = false;
        if (incomingRefreshRequested && call == null) schedulePoll(0);
        incomingRefreshRequested = false;
    }

    private void refresh(Call target) {
        if (!current(target) || target.refreshInFlight) return;
        target.refreshInFlight = true;
        boolean reportingConnected = target.everConnected;
        api.refreshDirectCall(target.id, target.accountId(), reportingConnected, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.DirectCall update) {
                target.refreshInFlight = false;
                if (!current(target)) return;
                applySnapshot(target, update);
                if (current(target)) {
                    schedulePoll(!reportingConnected && target.everConnected ? 0
                            : target.connected ? ACTIVE_POLL_MS : RINGING_POLL_MS);
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                target.refreshInFlight = false;
                if (!current(target)) return;
                if (failure.httpStatus() == 404) close(target, false, "Cuộc gọi đã kết thúc.");
                else if (failure.requiresSignIn() || failure.httpStatus() == 403 ||
                        SystemClock.elapsedRealtime() - target.lastSignalAt > LOST_SIGNAL_MS) fail(target, failure);
                else schedulePoll(RINGING_POLL_MS);
            }
        });
    }

    private void applySnapshot(Call target, Models.DirectCall updated) {
        if (!current(target)) return;
        UUID peerDevice = updated == null ? null : (target.outgoing() ? updated.calleeDeviceId() : updated.callerDeviceId());
        if (updated == null || !matches(target, updated) || (target.peerDevice != null && !target.peerDevice.equals(peerDevice))) {
            close(target, true, "Không thể xác minh cuộc gọi.");
            return;
        }
        target.peerDevice = peerDevice;
        target.lastSignalAt = SystemClock.elapsedRealtime();
        switch (updated.state()) {
            case DECLINED -> finishFromServer(target, "Người nhận đã từ chối.");
            case ENDED -> {
                if (target.outgoing() && updated.recipientBusy()) showRecipientBusy(target);
                else finishFromServer(target, "Cuộc gọi đã kết thúc.");
            }
            case EXPIRED -> finishFromServer(target, target.active ? "Đã mất kết nối cuộc gọi." : "Cuộc gọi không có phản hồi.");
            case RINGING -> {
                if (target.outgoing() && !target.active) target.screen.setStatus("Đang gọi...");
            }
            case ACTIVE -> {
                if (target.active) return;
                target.active = true;
                target.screen.accepted();
                if (target.remoteVideoReady) target.screen.showRemoteVideo();
                if (!target.connected) {
                    target.screen.setStatus("Đang kết nối…");
                    startConnectDeadline(target);
                }
                if (target.outgoing()) verifyAnswer(target, updated.answer());
            }
        }
    }

    private void finishFromServer(Call target, String message) {
        close(target, false, message);
        historyChanged.accept(target.accountId(), target.conversationId);
    }

    private void showRecipientBusy(Call target) {
        finishFromServer(target, null);
        if (!foreground || !authenticated(target.session)) return;
        View avatar = peerAvatar.apply(target.peer, target.peerName);
        CallScreen screen = CallScreen.showRecipientBusy(activity, target.peerName, avatar);
        recipientBusyScreen = screen;
        screen.onDismiss(() -> {
            if (recipientBusyScreen == screen) recipientBusyScreen = null;
        });
    }

    public View recipientBusyAvatar() {
        return recipientBusyScreen == null ? null : recipientBusyScreen.avatar();
    }

    private void closeRecipientBusyScreen() {
        CallScreen screen = recipientBusyScreen;
        recipientBusyScreen = null;
        if (screen != null) screen.close();
    }

    private boolean matches(Call target, Models.DirectCall updated) {
        return target.id.equals(updated.id()) && target.conversationId.equals(updated.conversationId()) &&
                target.binding != null && target.binding.keyId().equals(updated.keyId()) && target.media == updated.media() &&
                target.binding.caller().equals(updated.callerUserId()) && target.binding.callee().equals(updated.calleeUserId()) &&
                target.session.deviceId().equals(target.outgoing() ? updated.callerDeviceId() : updated.calleeDeviceId());
    }

    private void verifyAnswer(Call target, String answer) {
        keys.keyForId(target.conversationId, target.binding.keyId(), target.identity, new ApiClient.Callback<>() {
            @Override public void onSuccess(byte[] key) {
                try {
                    if (!current(target)) return;
                    CallSignal signal = CallSignal.decode(DirectCallCrypto.open(target.binding, DirectCallCrypto.Signal.ANSWER,
                            target.peerDevice, answer, key));
                    target.mediaConnection.applyAnswer(signal);
                } catch (Exception invalid) {
                    close(target, true, "Không thể xác minh người nhận cuộc gọi.");
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { fail(target, failure); }
        });
    }

    private void connectivity(Call target, PeerConnection.PeerConnectionState state) {
        if (!current(target)) return;
        switch (state) {
            case CONNECTED -> {
                target.connected = true;
                if (!target.everConnected) {
                    target.everConnected = true;
                    if (target.serverKnown && !target.refreshInFlight) schedulePoll(0);
                }
                if (target.connectionDeadline != null) main.removeCallbacks(target.connectionDeadline);
                target.screen.connected();
            }
            case DISCONNECTED -> {
                if (target.connected) {
                    target.connected = false;
                    target.screen.setStatus("Đang kết nối lại…");
                    startConnectDeadline(target);
                }
            }
            case FAILED, CLOSED -> close(target, true, "Không thể kết nối cuộc gọi.");
            default -> { }
        }
    }

    private void startConnectDeadline(Call target) {
        if (target.connectionDeadline != null) main.removeCallbacks(target.connectionDeadline);
        target.connectionDeadline = () -> {
            if (current(target) && !target.connected) close(target, true, "Không thể kết nối cuộc gọi. Hãy thử lại.");
        };
        main.postDelayed(target.connectionDeadline, 22_000L);
    }

    private void fail(Call target, ApiClient.ApiFailure failure) {
        if (!current(target)) return;
        close(target, true, null);
        switch (failure.code()) {
            case "CALL_BUSY" -> toast.accept("Một trong hai người đang có cuộc gọi.");
            case "CALL_PEER_UNAVAILABLE" -> toast.accept("Người nhận chưa sẵn sàng.");
            case "CALL_ENDED" -> toast.accept("Cuộc gọi đã kết thúc.");
            default -> failureFeedback.accept(failure, "Không thể thực hiện cuộc gọi. Hãy thử lại.");
        }
    }

    private void close(Call target, boolean notifyPeer, String message) {
        close(target, notifyPeer, message, true);
    }

    private void close(Call target, boolean notifyPeer, String message, boolean failed) {
        if (call != target) return;
        call = null;
        target.failed = failed;
        if (target.connectionDeadline != null) main.removeCallbacks(target.connectionDeadline);
        stopRinging(target);
        if (target.mediaConnection != null) target.mediaConnection.close();
        if (target.audio != null) target.audio.close();
        if (target.screen != null) target.screen.close();
        // Keep a still-ringing invitation available on Android when its in-app screen goes into the background.
        if (!target.outgoing() && (foreground || notifyPeer)) IncomingCallNotification.dismiss(activity, target.id);
        if (notifyPeer && (target.serverKnown || target.offerSubmitted)) {
            endRemote(target.id, target.conversationId, target.accountId(), target.everConnected, failed);
        }
        if (message != null) toast.accept(message);
        if (foreground && notificationScreenClosed != null) finishNotificationScreen(null);
        else schedulePoll(0);
    }

    private static void stopRinging(Call target) {
        if (target.ringtone != null) {
            target.ringtone.stop();
            target.ringtone = null;
        }
    }

    private void saveEarlyCancellation(Call target) {
        api.cancelDirectCallBeforeRinging(target.id, target.conversationId, target.media, target.accountId(),
                new ApiClient.Callback<>() {
                    @Override public void onSuccess(Void ignored) {
                        historyChanged.accept(target.accountId(), target.conversationId);
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (foreground && authenticated(target.session)) {
                            failureFeedback.accept(failure, "Không lưu được lịch sử cuộc gọi.");
                        }
                    }
                });
    }

    private void endRemote(UUID id, UUID conversationId, String accountId, boolean connected, boolean failed) {
        api.endDirectCall(id, accountId, connected, failed, new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) { historyChanged.accept(accountId, conversationId); }
            @Override public void onFailure(ApiClient.ApiFailure ignored) {
                // The server's ringing or activity timeout also expires a disconnected caller.
            }
        });
    }

    private void schedulePoll(long delay) {
        main.removeCallbacks(poll);
        if (foreground) main.postDelayed(poll, delay);
    }

    private boolean current(Call candidate) {
        return candidate != null && call == candidate && foreground && authenticated(candidate.session);
    }

    private boolean authenticated(Session expected) {
        Session current = api.currentSessionOrNull();
        return current != null && expected != null && current.userId().equals(expected.userId()) &&
                current.deviceId().equals(expected.deviceId()) && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static final class Call {
        final UUID id;
        final UUID conversationId;
        final Session session;
        final DeviceIdentityManager.DeviceIdentity identity;
        final UUID peer;
        final String peerName;
        final Models.CallMedia media;
        final Models.Conversation conversation;
        UUID peerDevice;
        DirectCallCrypto.Binding binding;
        CallScreen screen;
        CallAudio audio;
        WebRtcCall mediaConnection;
        Ringtone ringtone;
        CallSignal remoteOffer;
        Runnable connectionDeadline;
        long lastSignalAt;
        boolean offerSubmitted;
        boolean permissionResultPending;
        boolean serverKnown;
        boolean accepting;
        boolean active;
        boolean connected;
        boolean everConnected;
        boolean remoteVideoReady;
        boolean failed;
        boolean refreshInFlight;
        boolean muted;
        boolean speaker;

        Call(UUID id, UUID conversationId, Session session, DeviceIdentityManager.DeviceIdentity identity, UUID peer,
                String peerName, Models.CallMedia media, Models.Conversation conversation) {
            this.id = id;
            this.conversationId = conversationId;
            this.session = session;
            this.identity = identity;
            this.peer = peer;
            this.peerName = peerName;
            this.media = media;
            this.conversation = conversation;
            this.speaker = media == Models.CallMedia.VIDEO;
        }

        boolean outgoing() { return conversation != null; }
        String accountId() { return session.userId().toString(); }
    }
}
