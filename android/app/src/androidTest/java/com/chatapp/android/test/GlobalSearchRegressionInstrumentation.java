package com.chatapp.android.test;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.chatapp.android.MainActivity;
import com.chatapp.android.model.Models;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Exercises real Android view ownership without an account, API calls or persisted test data. */
public final class GlobalSearchRegressionInstrumentation extends Instrumentation {
    private MainActivity activity;
    private LinearLayout home;
    private LinearLayout results;
    private View homeRow;
    private View searchRow;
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
        if (arguments != null && "demo-seed-interop".equals(arguments.getString("suite"))) {
            try {
                DemoSeedInstrumentation.verifyNodeInterop();
                DemoSeedInstrumentation.verifyFixtureAssets(getContext());
                report.putString("stream", "PASS: demo seed message, attachment and asset interoperability.\n");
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
            onMain(this::checkViewOwnership);
            onMain(this::startPreviewCheck);
            long deadline = SystemClock.uptimeMillis() + 5000;
            boolean[] previewReady = {false};
            while (!previewReady[0] && SystemClock.uptimeMillis() < deadline) {
                onMain(() -> previewReady[0] = searchRow.getContentDescription().toString()
                        .contains("Tin nhắn chưa thể hiển thị"));
                if (!previewReady[0]) SystemClock.sleep(25);
            }
            require(previewReady[0], "Search preview remained in its loading state.");
            onMain(() -> {
                require(homeRow.getParent() == home, "Preview completion removed the home row.");
                require(homeRow.getContentDescription().toString().contains("Chưa có tin nhắn"),
                        "Search preview completion changed the home preview.");
            });
            report.putString("stream", "PASS: matching cached chat; independent rows; repeated search; "
                    + "no match; clear search; home restoration; asynchronous search preview.\n");
            finish(Activity.RESULT_OK, report);
        } catch (Throwable failure) {
            report.putString("stream", "FAIL: " + failure + "\n");
            finish(Activity.RESULT_CANCELED, report);
        }
    }

    private void checkViewOwnership() throws Exception {
        Models.Conversation conversation = conversation(null);
        cache(conversation);
        home = new LinearLayout(activity);
        results = new LinearLayout(activity);
        Object binding = invoke("conversationRow", new Class<?>[] {Models.Conversation.class}, conversation);
        homeRow = (View) field(binding, "row");
        home.addView(homeRow);

        render("kiểm thử");
        searchRow = resultRow();
        require(searchRow != homeRow, "Search reused the home row instance.");
        require(homeRow.getParent() == home, "Search removed the row from the home list.");
        require(searchRow.hasOnClickListeners(), "Search row cannot open its conversation.");
        require(searchRow.getContentDescription().equals(homeRow.getContentDescription()),
                "Search row lost its conversation title or preview.");

        View firstSearchRow = searchRow;
        results.removeAllViews();
        render("KIỂM THỬ");
        searchRow = resultRow();
        require(searchRow != firstSearchRow, "Repeated search reused a row in a detached container.");
        require(homeRow.getParent() == home, "Repeated search changed the home list.");

        results.removeAllViews();
        render("không có đoạn chat này");
        require(results.getChildCount() == 0, "A nonmatching chat remained in the results.");
        invoke("renderGlobalUserSearch", new Class<?>[] {String.class, LinearLayout.class, boolean.class},
                "", results, false);
        require(homeRow.getParent() == home, "Clearing search removed the home row.");
        invoke("renderConversationList", new Class<?>[] {LinearLayout.class, TextView.class,
                List.class, String.class}, home, new TextView(activity), List.of(conversation), "");
        require(home.getChildCount() == 1 && home.getChildAt(0) == homeRow,
                "Returning to home did not restore its cached conversation row.");
    }

    private void startPreviewCheck() throws Exception {
        Models.WireMessage latest = new Models.WireMessage(
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                UUID.fromString("00000000-0000-0000-0000-000000000003"),
                UUID.fromString("00000000-0000-0000-0000-000000000004"),
                null, 1, 1, (short) 1, "TEXT", "invalid", "invalid", "", null, List.of());
        cache(conversation(latest));
        results.removeAllViews();
        render("tiếng Việt");
        searchRow = resultRow();
    }

    private Models.Conversation conversation(Models.WireMessage latest) {
        return new Models.Conversation(conversationId, "DIRECT", title, null, 1, "ACTIVE",
                true, false, List.of(), Map.of(), latest);
    }

    private void cache(Models.Conversation conversation) throws Exception {
        setField("cachedGlobalSearchConversations", List.of(conversation));
        setField("cachedGlobalSearchFriends", List.of());
        setField("cachedGlobalSearchIncomingFriends", List.of());
    }

    private void render(String query) throws Exception {
        invoke("renderCachedGlobalSearchResults", new Class<?>[] {String.class, LinearLayout.class},
                query, results);
    }

    private View resultRow() {
        require(results.getChildCount() == 1, "Expected one cached results section.");
        LinearLayout section = (LinearLayout) results.getChildAt(0);
        require(section.getChildCount() == 2, "Expected a heading and one conversation row.");
        return section.getChildAt(1);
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

    private Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private void setField(String name, Object value) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(activity, value);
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
