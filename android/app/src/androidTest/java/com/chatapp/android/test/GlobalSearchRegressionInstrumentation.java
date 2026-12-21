package com.chatapp.android.test;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.chatapp.android.ChatMediaInstrumentation;
import com.chatapp.android.MainActivity;
import com.chatapp.android.call.DirectCallInstrumentation;
import com.chatapp.android.model.Models;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Runs Android regressions against the isolated test build. */
public final class GlobalSearchRegressionInstrumentation extends Instrumentation {
    private MainActivity activity;
    private LinearLayout home;
    private TextView result;
    private final UUID conversationId = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final String title = "Đoạn chat kiểm thử tiếng Việt";
    private Bundle arguments;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments;
        start();
    }

    @Override
    public void onStart() {
        Bundle report = new Bundle();
        if (arguments != null && "conversation-actions".equals(arguments.getString("suite"))) {
            try {
                ConversationActionsInstrumentation.verify(this);
                report.putString("stream", "PASS: conversation and friend menus, account-scoped history, and Room upgrade.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "group-key-cutover-export".equals(arguments.getString("suite"))) {
            try {
                GroupKeyCutoverExport.export(getTargetContext());
                report.putString("stream", "PASS: group-cutover-output.json\n");
                finish(Activity.RESULT_OK, report);
            } catch (Exception failure) {
                report.putString("stream", "FAIL: " + failure.getMessage() + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "device-switch-ack".equals(arguments.getString("suite"))) {
            try {
                DeviceSwitchAckInstrumentation.run(this);
                report.putString("stream", "PASS: device switch reloads and acknowledges transferred keys.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "offline-actions".equals(arguments.getString("suite"))) {
            try {
                OfflineActionsInstrumentation.run(this);
                report.putString("stream", "PASS: offline actions, preserved drafts and disabled automatic outbox recovery.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "emoji-composer".equals(arguments.getString("suite"))) {
            try {
                OfflineActionsInstrumentation.verifyOfflineActions(this);
                report.putString("stream", "PASS: composer placement, emoji insertion, control visibility and panel Back.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "group-member-limit".equals(arguments.getString("suite"))) {
            try {
                GroupMemberLimitInstrumentation.run(this);
                report.putString("stream", "PASS: group capacity, member selection and toolbar alignment.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "group-live-sync".equals(arguments.getString("suite"))) {
            try {
                boolean duringTransition = "transition".equals(arguments.getString("case"));
                GroupLiveSyncInstrumentation.run(this, duringTransition);
                report.putString("stream", duringTransition
                        ? "PASS: Chat nhóm renders a Room update received during the filter transition.\n"
                        : "PASS: newly added group appears while the recipient stays online.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Exception | AssertionError failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        boolean postingTest = arguments != null && "incoming-call-notification".equals(arguments.getString("suite"));
        boolean relayTest = arguments != null && "turn-relay".equals(arguments.getString("suite"));
        if (postingTest || relayTest || (arguments != null && "direct-calls".equals(arguments.getString("suite")))) {
            try {
                if (relayTest) {
                    report.putString("stream", "PASS: " + DirectCallInstrumentation.verifyRelayCandidate(this) + "\n");
                } else if (postingTest) {
                    DirectCallInstrumentation.verifyBackgroundNotification(this);
                    report.putString("stream", "PASS: Android posted the incoming call notification from the background.\n"
                            + "Full-screen call alerts allowed: "
                            + com.chatapp.android.call.IncomingCallNotification.canShowFullScreen(getTargetContext()) + "\n");
                } else {
                    DirectCallInstrumentation.run(this);
                    report.putString("stream", "PASS: authenticated call signaling and native peer connection.\n");
                }
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "message-recall".equals(arguments.getString("suite"))) {
            try {
                MessageRecallInstrumentation.verify(this);
                report.putString("stream", "PASS: Room recall, message actions, inline timestamps, and group photo badges.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "message-interactions".equals(arguments.getString("suite"))) {
            try {
                MessageInteractionsInstrumentation.verify(getTargetContext());
                report.putString("stream", "PASS: encrypted quotes, reactions bound to the target, and Room V6 to V7.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "attachment-upload".equals(arguments.getString("suite"))) {
            try {
                ChatMediaInstrumentation.verifyChunkedUpload(this);
                report.putString("stream", "PASS: large attachment, circular progress and hidden interrupted upload.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "progressive-video".equals(arguments.getString("suite"))) {
            try {
                ChatMediaInstrumentation.verifyProgressiveVideo(this);
                report.putString("stream", "PASS: progressive video playback.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "chat-media".equals(arguments.getString("suite"))) {
            try {
                ChatMediaInstrumentation.verify(this, arguments.getString("videoFixture"));
                report.putString("stream", "PASS: mixed gallery, encrypted video chunks, thumbnail, full-screen controls and cleanup.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "demo-seed-interop".equals(arguments.getString("suite"))) {
            try {
                DemoSeedInstrumentation.verifyNodeInterop(getContext());
                DemoSeedInstrumentation.verifyFixtureAssets(getContext());
                UnifiedChatRoomMigration.verify(getTargetContext());
                report.putString("stream", "PASS: shared encryption fixtures, attachment chunks, and Room cutover.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                report.putString("stream", "FAIL: " + failure + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "password-change".equals(arguments.getString("suite"))) {
            try {
                PasswordChangeInstrumentation.run(this);
                report.putString("stream", "PASS: password-change OTP and shared password form.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "device-switch-qr".equals(arguments.getString("suite"))) {
            try {
                DeviceSwitchQrInstrumentation.run(this);
                report.putString("stream", "PASS: encrypted device-switch QR, key wrapping and rejection cases.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                java.io.StringWriter details = new java.io.StringWriter();
                failure.printStackTrace(new java.io.PrintWriter(details));
                report.putString("stream", "FAIL: " + details + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "registration".equals(arguments.getString("suite"))) {
            try {
                RegistrationInstrumentation.run(this);
                report.putString("stream", "PASS: registration pending state, device keys, retry and loading UI.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                report.putString("stream", "FAIL: " + failure + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        if (arguments != null && "people".equals(arguments.getString("suite"))) {
            try {
                SearchPeopleInstrumentation.run(this);
                report.putString("stream", "PASS: search people rows, details, message states and parsing.\n");
                finish(Activity.RESULT_OK, report);
            } catch (Throwable failure) {
                report.putString("stream", "FAIL: " + failure + "\n");
                finish(Activity.RESULT_CANCELED, report);
            }
            return;
        }
        try {
            Intent intent = new Intent(getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity = (MainActivity) startActivitySync(intent);
            waitForIdleSync();
            onMain(this::checkChatListAndPreview);
            report.putString("stream", "PASS: chat list search, cached row restoration and unavailable preview.\n");
            finish(Activity.RESULT_OK, report);
        } catch (Throwable failure) {
            report.putString("stream", "FAIL: " + failure + "\n");
            finish(Activity.RESULT_CANCELED, report);
        }
    }

    private void checkChatListAndPreview() throws Exception {
        home = new LinearLayout(activity);
        result = new TextView(activity);
        result.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        Models.Conversation conversation = conversation(1, null);
        render(conversation, "kiểm thử");
        require(home.getChildCount() == 1, "The matching chat is absent.");
        View row = home.getChildAt(0);
        require(row.hasOnClickListeners(), "The chat row cannot open its conversation.");

        render(conversation, "KIỂM THỬ");
        require(home.getChildCount() == 1 && home.getChildAt(0) == row,
                "Case-insensitive search did not reuse the matching chat row.");
        render(conversation, "không có đoạn chat này");
        require(home.getChildCount() == 0, "A nonmatching chat remained in the results.");
        render(conversation, "");
        require(home.getChildCount() == 1 && home.getChildAt(0) == row,
                "Clearing the query did not restore the cached chat row.");

        Models.WireMessage latest = new Models.WireMessage(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), 2, UUID.randomUUID(), "TEXT",
                "unavailable-nonce", "unavailable-ciphertext", "", List.of());
        render(conversation(2, latest), "");
        String description = row.getContentDescription().toString();
        require(description.contains("Tin nhắn chưa thể hiển thị") && !description.contains(latest.ciphertext),
                "The unavailable preview displayed an invalid payload.");
        render(conversation(3, null), "");
        require(!row.getContentDescription().toString().contains("Tin nhắn chưa thể hiển thị"),
                "Rebinding a newer sequence retained the prior preview.");
    }

    private Models.Conversation conversation(long sequence, Models.WireMessage latest) {
        return new Models.Conversation(conversationId, "DIRECT", title, null, null, "ACTIVE",
                true, false, List.of(), Map.of(), sequence, latest);
    }

    private void render(Models.Conversation conversation, String query) throws Exception {
        invoke("renderConversationList", new Class<?>[] {LinearLayout.class, TextView.class, List.class, String.class},
                home, result, List.of(conversation), query);
    }

    private Object invoke(String name, Class<?>[] parameterTypes, Object... arguments) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        try {
            return method.invoke(activity, arguments);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failure;
        }
    }

    private void onMain(CheckedAction action) throws Exception {
        Exception[] failure = {null};
        runOnMainSync(() -> {
            try {
                action.run();
            } catch (Exception exception) {
                failure[0] = exception;
            }
        });
        if (failure[0] != null) throw failure[0];
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private interface CheckedAction {
        void run() throws Exception;
    }
}
