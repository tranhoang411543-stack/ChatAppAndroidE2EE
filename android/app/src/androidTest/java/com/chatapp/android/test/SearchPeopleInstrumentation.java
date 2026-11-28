package com.chatapp.android.test;

import android.app.Instrumentation;
import android.content.Intent;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.chatapp.android.MainActivity;
import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;

import org.json.JSONObject;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Checks search rows and dialog states without sending requests or changing account data. */
public final class SearchPeopleInstrumentation {
    private MainActivity activity;

    public static void run(Instrumentation instrumentation) throws Exception {
        SearchPeopleInstrumentation checks = new SearchPeopleInstrumentation();
        Intent intent = new Intent(instrumentation.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        checks.activity = (MainActivity) instrumentation.startActivitySync(intent);
        instrumentation.waitForIdleSync();
        Exception[] failure = {null};
        instrumentation.runOnMainSync(() -> {
            try {
                checks.checkRowsAndDetails();
                checks.checkLongText();
            }
            catch (Exception exception) { failure[0] = exception; }
        });
        if (failure[0] != null) throw failure[0];
        checks.checkParsing();
    }

    private void checkRowsAndDetails() throws Exception {
        List<Models.Profile> profiles = List.of(
                profile("Đã kết bạn", "ACCEPTED"),
                profile("Lời mời đến", "PENDING_INCOMING"),
                profile("Đã gửi", "PENDING_OUTGOING"),
                profile("Chưa kết bạn", "NONE"));
        LinearLayout results = new LinearLayout(activity);
        invoke(activity, "renderGlobalRemoteSearchResults",
                new Class<?>[] {List.class, String.class, LinearLayout.class}, profiles, "kiểm thử", results);
        require(results.getChildCount() == 1, "Expected one search result container.");
        ViewGroup section = (ViewGroup) results.getChildAt(0);
        require(section.getChildCount() == 4, "A friendship state was hidden from search.");
        for (int i = 0; i < profiles.size(); i++) {
            View row = section.getChildAt(i);
            require(row.hasOnClickListeners(), "A search result cannot open its profile.");
            require(labels(row).contains(profiles.get(i).displayName), "A result lost its name.");
        }
        require(!labels(section.getChildAt(0)).contains("Bạn bè"), "Friend status is still shown in search.");
        require(button(section.getChildAt(0), "OK") == null, "Friend has an unexpected action.");
        require(button(section.getChildAt(1), "OK") == null, "Incoming request can be accepted in search.");
        require(!button(section.getChildAt(2), "Đã gửi").isEnabled(), "Outgoing request can be sent twice.");
        require(button(section.getChildAt(3), "Kết bạn").isEnabled(), "Stranger cannot receive a request.");

        for (Models.Profile profile : profiles) {
            LinearLayout details = new LinearLayout(activity);
            details.setOrientation(LinearLayout.VERTICAL);
            Button message = new Button(activity);
            message.setEnabled(false);
            TextView hint = new TextView(activity);
            hint.setVisibility(View.INVISIBLE);
            Object fields = invoke(activity, "createSearchProfileFields",
                    new Class<?>[] {LinearLayout.class, TextView.class}, details, hint);
            require(details.getChildCount() == 3, "Expected all three rows while loading.");
            require(labels(details).stream().filter(String::isEmpty).count() == 3,
                    "All three values should remain empty while loading.");
            View[] rows = {details.getChildAt(0), details.getChildAt(1), details.getChildAt(2)};
            layoutAtWidth(details, 200);
            int loadingHeight = details.getMeasuredHeight();
            invoke(activity, "renderSearchProfileDetails",
                    new Class<?>[] {fields.getClass(), Button.class, Models.Profile.class},
                    fields, message, profile);
            layoutAtWidth(details, 200);
            require(details.getMeasuredHeight() == loadingHeight, "Profile height changed after loading.");
            for (int i = 0; i < rows.length; i++) {
                require(details.getChildAt(i) == rows[i], "A profile row was replaced after loading.");
            }
            List<String> text = labels(details);
            require(text.contains("Tên") && text.contains(profile.displayName), "Name missing from dialog.");
            require(text.contains("Ngày sinh") && text.contains("02/01/2000"), "Birth date missing from dialog.");
            require(text.contains("Giới tính") && text.contains("Nam"), "Gender missing from dialog.");
            require(message.isEnabled() == !"PENDING_OUTGOING".equals(profile.friendshipStatus),
                    "Message button has the wrong friendship state.");
            String expectedAction = "ACCEPTED".equals(profile.friendshipStatus) ? "Nhắn tin"
                    : "PENDING_OUTGOING".equals(profile.friendshipStatus) ? "Đã gửi" : "Kết bạn";
            require(expectedAction.contentEquals(message.getText()), "Wrong profile action label.");
            require(hint.getVisibility() == View.INVISIBLE, "Unexpected profile hint.");
        }

        for (boolean incoming : new boolean[] {false, true}) {
            Models.Friend friend = new Models.Friend(UUID.randomUUID(), "test_person", "Người kiểm thử",
                    incoming ? "PENDING" : "ACCEPTED", incoming);
            View row = (View) invoke(activity, "friendRow",
                    new Class<?>[] {Models.Friend.class, boolean.class}, friend, incoming);
            require(row.hasOnClickListeners(), "Friend or incoming-request row cannot open a profile.");
            require(row.getContentDescription().toString().startsWith("Xem thông tin"),
                    "Friend row does not identify the profile action.");
            require((button(row, "OK") != null) == incoming, "Incoming accept action changed in Friends tab.");
            require((button(row, "Xoá") != null) == incoming, "Incoming reject action changed in Friends tab.");
            if (incoming) {
                require(button(row, "OK").hasOnClickListeners(), "Accept action has no listener.");
                require(button(row, "Xoá").hasOnClickListeners(), "Reject action has no listener.");
            }
        }
    }

    private void checkParsing() throws Exception {
        JSONObject response = new JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("handle", "test_person")
                .put("displayName", "Người kiểm thử")
                .put("birthDate", "2000-01-02")
                .put("gender", "FEMALE")
                .put("friendshipStatus", "ACCEPTED");
        Method parser = ApiClient.class.getDeclaredMethod("parseSearchProfile", JSONObject.class);
        parser.setAccessible(true);
        Models.Profile profile = (Models.Profile) parser.invoke(null, response);
        require("ACCEPTED".equals(profile.friendshipStatus), "Friendship state not parsed.");
        require("2000-01-02".equals(profile.birthDate) && "FEMALE".equals(profile.gender),
                "Profile details not parsed.");
        response.put("birthDate", JSONObject.NULL).put("gender", JSONObject.NULL);
        profile = (Models.Profile) parser.invoke(null, response);
        require(profile.birthDate.isEmpty() && profile.gender.isEmpty(), "Null details not handled.");
    }

    private void checkLongText() throws Exception {
        String longValue = "Nguyễn Hoàng Minh Anh Phương Thảo với tên hiển thị rất dài";
        LinearLayout popupRow = (LinearLayout) invoke(activity, "searchProfileInfoRow",
                new Class<?>[] {String.class, String.class, boolean.class}, "Tên", longValue, true);
        layoutAtWidth(popupRow, 200);
        LinearLayout popupColumns = (LinearLayout) popupRow.getChildAt(0);
        require(popupColumns.getMinimumHeight() == dp(48), "Popup row height changed.");
        assertOneLineEllipsis((TextView) popupColumns.getChildAt(1), longValue);

        LinearLayout action = (LinearLayout) invoke(activity, "profileActionRow",
                new Class<?>[] {int.class, String.class, String.class, Runnable.class},
                android.R.drawable.ic_menu_info_details, longValue, "", (Runnable) () -> {});
        layoutAtWidth(action, 200);
        LinearLayout actionLabels = (LinearLayout) action.getChildAt(1);
        assertOneLineEllipsis((TextView) actionLabels.getChildAt(0), longValue);

        LinearLayout deviceDetails = new LinearLayout(activity);
        deviceDetails.setOrientation(LinearLayout.VERTICAL);
        invoke(activity, "addDeviceDetailRow",
                new Class<?>[] {LinearLayout.class, String.class, String.class},
                deviceDetails, "Vị trí", longValue);
        layoutAtWidth(deviceDetails, 200);
        LinearLayout deviceRow = (LinearLayout) deviceDetails.getChildAt(0);
        assertOneLineEllipsis((TextView) deviceRow.getChildAt(1), longValue);

        String bio = "Dòng một\nDòng hai\nDòng ba\nDòng bốn\nDòng năm";
        LinearLayout bioSection = (LinearLayout) invoke(activity, "personalInfoBioRow",
                new Class<?>[] {String.class, Runnable.class}, bio, null);
        TextView bioText = (TextView) bioSection.getChildAt(1);
        require(bioText.getMinLines() == 4 && bioText.getMaxLines() == 4,
                "The introduction no longer reserves four lines.");
        require(bio.equals(bioText.getText().toString()), "The introduction text changed.");
    }

    private void layoutAtWidth(View view, int widthDp) {
        int width = View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY);
        int height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        view.measure(width, height);
        view.layout(0, 0, view.getMeasuredWidth(), view.getMeasuredHeight());
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private static void assertOneLineEllipsis(TextView view, String fullValue) {
        require(view.getMaxLines() == 1 && view.getEllipsize() == TextUtils.TruncateAt.END,
                "Expected a single line with end ellipsis.");
        require(view.getLayout() != null && view.getLayout().getLineCount() == 1
                && view.getLayout().getEllipsisCount(0) > 0, "A long value was not visibly ellipsized.");
        require(fullValue.contentEquals(view.getText()), "The original value was changed.");
    }

    private Models.Profile profile(String name, String status) {
        return new Models.Profile(UUID.randomUUID(), "test_person", name, "", false, "", false,
                "", "", "2000-01-02", "MALE", false, null,
                "PENDING_OUTGOING".equals(status), status);
    }

    private static Object invoke(Object target, String method, Class<?>[] types, Object... args) throws Exception {
        Method found = target.getClass().getDeclaredMethod(method, types);
        found.setAccessible(true);
        try { return found.invoke(target, args); }
        catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failure;
        }
    }

    private static List<String> labels(View view) {
        List<String> text = new ArrayList<>();
        if (view instanceof TextView) text.add(((TextView) view).getText().toString());
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) text.addAll(labels(group.getChildAt(i)));
        }
        return text;
    }

    private static Button button(View view, String label) {
        if (view instanceof Button && label.contentEquals(((Button) view).getText())) return (Button) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = button(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
