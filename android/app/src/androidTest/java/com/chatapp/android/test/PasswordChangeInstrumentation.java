package com.chatapp.android.test;

import android.app.Instrumentation;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.chatapp.android.MainActivity;
import com.chatapp.android.R;
import com.chatapp.android.network.ApiClient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.UUID;

/** Exercises the real password-change views with disposable, non-network fixtures. */
public final class PasswordChangeInstrumentation {
    private PasswordChangeInstrumentation() { }

    public static void run(Instrumentation instrumentation) throws Exception {
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(instrumentation.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
        Throwable[] failure = {null};
        instrumentation.runOnMainSync(() -> {
            try {
                Field challenge = MainActivity.class.getDeclaredField("passwordChangeChallenge");
                challenge.setAccessible(true);
                Method otpPage = MainActivity.class.getDeclaredMethod("renderChangePasswordPage", LinearLayout.class);
                otpPage.setAccessible(true);
                for (String method : new String[] {"TOTP", "EMAIL"}) {
                    challenge.set(activity, new ApiClient.PasswordChangeChallenge(UUID.randomUUID(), method));
                    LinearLayout content = new LinearLayout(activity);
                    content.setOrientation(LinearLayout.VERTICAL);
                    otpPage.invoke(activity, content);
                    String expected = "TOTP".equals(method) ? "ứng dụng xác thực" : "email của bạn";
                    require(containsText(content, expected), "OTP instructions are missing.");
                    ArrayList<EditText> fields = new ArrayList<>();
                    collectInputs(content, fields);
                    require(fields.size() == 1, "OTP screen must have one input.");
                    EditText code = fields.get(0);
                    code.setText("ab12345678");
                    require("123456".contentEquals(code.getText()), "OTP input must accept six digits only.");
                    code.setText("12");
                    Button confirm = findButton(content, "Xác nhận");
                    require(confirm != null, "OTP confirmation is missing.");
                    confirm.performClick();
                    require(confirm.isEnabled(), "Invalid OTP disabled the confirmation action.");
                }

                Field verified = MainActivity.class.getDeclaredField("passwordChangeVerified");
                verified.setAccessible(true);
                verified.setBoolean(activity, true);
                Class<?> authScreen = Class.forName(MainActivity.class.getName() + "$AuthScreen");
                Method showAuth = MainActivity.class.getDeclaredMethod("showAuth", authScreen);
                showAuth.setAccessible(true);
                Object newPasswordScreen = enumValue(authScreen, "CHANGE_PASSWORD_NEW");
                showAuth.invoke(activity, newPasswordScreen);
                ViewGroup root = activity.findViewById(R.id.app_root);
                View incoming = root.getChildAt(0);
                require(containsText(incoming, "Đặt lại mật khẩu mới"), "Shared password-screen title is missing.");
                ArrayList<EditText> fields = new ArrayList<>();
                collectInputs(incoming, fields);
                require(fields.size() == 2, "Password screen must contain exactly two inputs.");
                require("Nhập mật khẩu mới".contentEquals(fields.get(0).getHint()), "New-password input is missing.");
                require("Nhập lại mật khẩu mới".contentEquals(fields.get(1).getHint()), "Confirmation input is missing.");
                Button confirm = findButton(incoming, "Xác nhận");
                require(confirm != null, "Password confirmation is missing.");
                fields.get(0).setText("FixturePasswordA1!");
                fields.get(1).setText("FixturePasswordB1!");
                confirm.performClick();
                require(confirm.isEnabled(), "Mismatched passwords disabled the confirmation action.");
                Field currentScreen = MainActivity.class.getDeclaredField("authScreen");
                currentScreen.setAccessible(true);
                require(currentScreen.get(activity) == newPasswordScreen, "Invalid input left the password screen.");
                challenge.set(activity, null);
                verified.setBoolean(activity, false);
            } catch (Throwable exception) {
                failure[0] = exception;
            }
        });
        instrumentation.runOnMainSync(activity::finish);
        if (failure[0] != null) throw new AssertionError("Password-change UI check failed.", failure[0]);
    }

    private static Object enumValue(Class<?> type, String name) {
        for (Object value : type.getEnumConstants()) if (((Enum<?>) value).name().equals(name)) return value;
        throw new AssertionError("Missing screen " + name);
    }

    private static boolean containsText(View view, String text) {
        if (view instanceof TextView item && item.getText().toString().contains(text)) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), text)) return true;
        }
        return false;
    }

    private static void collectInputs(View view, ArrayList<EditText> result) {
        if (view instanceof EditText input) result.add(input);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) collectInputs(group.getChildAt(i), result);
        }
    }

    private static Button findButton(View view, String label) {
        if (view instanceof Button button && label.contentEquals(button.getText())) return button;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = findButton(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
