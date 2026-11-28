package com.chatapp.android.test;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Animatable;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.chatapp.android.MainActivity;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.storage.PendingRegistrationStore;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.KeyStore;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Device-side regression checks use isolated preferences and remove their test-only device keys. */
public final class RegistrationInstrumentation {
    private RegistrationInstrumentation() {}

    public static void run(Instrumentation instrumentation) throws Exception {
        cleanupFixtures(instrumentation.getTargetContext());
        String namespace = "registration_test_" + UUID.randomUUID() + "_";
        Context isolated = new ContextWrapper(instrumentation.getTargetContext()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(namespace + name, mode);
            }
        };
        PendingRegistrationStore store = new PendingRegistrationStore(isolated);
        DeviceIdentityManager identities = new DeviceIdentityManager(isolated);
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        boolean hadSetupKey = keyStore.containsAlias("chatapp.registration-setup.v1");
        UUID registrationId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        String email = "fixture@example.test";
        String token = "test-only-setup-token";
        DeviceIdentityManager.DeviceIdentity identity = null;
        try {
            Set<String> before = deviceAliases(keyStore);
            store.savePending(email, registrationId);
            require(deviceAliases(keyStore).equals(before), "Device keys appeared before OTP.");
            require(isolated.getSharedPreferences("chatapp_device_identity", Context.MODE_PRIVATE).getAll().isEmpty(),
                    "Device ID appeared before OTP.");
            PendingRegistrationStore.Pending waiting = new PendingRegistrationStore(isolated).read();
            require(waiting != null && waiting.registrationId.equals(registrationId) && waiting.setupToken == null,
                    "Pending registration did not survive a store restart.");
            try {
                store.saveSetup(UUID.randomUUID(), accountId, token);
                throw new AssertionError("Setup was saved for a different pending registration.");
            } catch (java.security.GeneralSecurityException expected) { }
            store.saveSetup(registrationId, accountId, token);
            SharedPreferences raw = isolated.getSharedPreferences("chatapp_pending_registration", Context.MODE_PRIVATE);
            require(!raw.getAll().toString().contains(token), "Setup credential was stored in plaintext.");
            PendingRegistrationStore.Pending resumed = new PendingRegistrationStore(isolated).read();
            require(resumed != null && resumed.verified && accountId.equals(resumed.userId) && token.equals(resumed.setupToken),
                    "Verified setup could not resume after restart.");
            identity = identities.getOrCreateForRegistration(email, registrationId);
            UUID firstDeviceId = identity.deviceId();
            require(deviceAliases(keyStore).size() == before.size() + 2, "Verified registration did not create two device keys.");
            require(identities.getOrCreateForRegistration(email, registrationId).deviceId().equals(firstDeviceId),
                    "Retry changed device identity.");
            require(identities.getOrCreateForAccount(email).deviceId().equals(firstDeviceId),
                    "Login did not reuse the registered identity.");
            verifyLoadingScreen(instrumentation);
        } finally {
            if (identity != null) identities.forgetDevice(identity.deviceId());
            store.clear();
            if (!hadSetupKey) keyStore.deleteEntry("chatapp.registration-setup.v1");
            instrumentation.getTargetContext().deleteSharedPreferences(namespace + "chatapp_device_identity");
            instrumentation.getTargetContext().deleteSharedPreferences(namespace + "chatapp_pending_registration");
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void verifyLoadingScreen(Instrumentation instrumentation) throws Exception {
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(instrumentation.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Class<? extends Enum> authClass = (Class<? extends Enum>) Class.forName("com.chatapp.android.MainActivity$AuthScreen");
        Method showAuth = MainActivity.class.getDeclaredMethod("showAuth", authClass);
        showAuth.setAccessible(true);
        Field authField = MainActivity.class.getDeclaredField("authScreen");
        authField.setAccessible(true);
        Field rootField = MainActivity.class.getDeclaredField("root");
        rootField.setAccessible(true);
        Object oldScreen = authField.get(activity);
        onMain(instrumentation, () -> {
            showAuth.invoke(activity, Enum.valueOf(authClass, "REGISTRATION_SETUP"));
            // Leave the screen rendered without starting a request for this synthetic view check.
            authField.set(activity, oldScreen);
        });
        boolean[] settled = {false};
        long deadline = SystemClock.uptimeMillis() + 5000;
        while (!settled[0] && SystemClock.uptimeMillis() < deadline) {
            onMain(instrumentation, () -> {
                ViewGroup root = (ViewGroup) rootField.get(activity);
                settled[0] = root.getChildCount() == 1 && Math.abs(root.getChildAt(0).getTranslationX()) < 0.5f;
            });
            if (!settled[0]) SystemClock.sleep(50);
        }
        require(settled[0], "Screen transition did not finish.");
        onMain(instrumentation, () -> {
                View root = (View) rootField.get(activity);
                TextView text = (TextView) find(root, "Đang thiết lập khoá thiết bị");
                require(text != null && text.isShown() && text.getGravity() == Gravity.CENTER,
                        "Loading label is not centered or visible.");
                ImageView image = spinner(root);
                require(image != null && image.isShown() && image.getDrawable() instanceof Animatable,
                        "Animated supplied spinner is missing.");
                require(((Animatable) image.getDrawable()).isRunning(), "Spinner is not rotating.");
                int expected = Math.round(128 * activity.getResources().getDisplayMetrics().density);
                require(image.getWidth() == expected && image.getHeight() == expected, "Spinner has wrong dimensions.");
                float density = activity.getResources().getDisplayMetrics().density;
                require(text.getCurrentTextColor() == android.graphics.Color.rgb(64, 64, 64), "Loading text has wrong color.");
                require(((LinearLayout.LayoutParams) text.getLayoutParams()).topMargin == Math.round(32 * density),
                        "Loading text has wrong spacing from spinner.");
                require(text.getLineSpacingExtra() == Math.round(4 * density), "Loading text has wrong line spacing.");
                ViewGroup container = (ViewGroup) text.getParent();
                int inset = Math.round(16 * density);
                require(container.getPaddingLeft() == inset && container.getPaddingRight() == inset
                                && container.getPaddingTop() == inset && container.getPaddingBottom() == inset,
                        "Loading content has wrong padding.");
                int[] location = new int[2];
                image.getLocationOnScreen(location);
                int displayWidth = activity.getResources().getDisplayMetrics().widthPixels;
                require(Math.abs(location[0] + image.getWidth() / 2 - displayWidth / 2) <= 2,
                        "Spinner is not centered horizontally: x=" + location[0] + ", width=" + image.getWidth()
                                + ", display=" + displayWidth);
                int[] textLocation = new int[2];
                int[] rootLocation = new int[2];
                text.getLocationOnScreen(textLocation);
                root.getLocationOnScreen(rootLocation);
                int groupCenter = (location[1] + textLocation[1] + text.getHeight()) / 2;
                int availableCenter = rootLocation[1] + root.getPaddingTop()
                        + (root.getHeight() - root.getPaddingTop() - root.getPaddingBottom()) / 2;
                require(Math.abs(groupCenter - availableCenter) <= Math.round(3 * activity.getResources().getDisplayMetrics().density),
                        "Spinner and text are not centered vertically: group=" + groupCenter + ", available=" + availableCenter);
        });
        instrumentation.runOnMainSync(activity::recreate);
        instrumentation.waitForIdleSync();
    }

    private static void cleanupFixtures(Context target) throws Exception {
        File directory = new File(target.getApplicationInfo().dataDir, "shared_prefs");
        File[] files = directory.listFiles((dir, name) -> name.matches(
                "registration_test_[0-9a-f-]{36}_chatapp_device_identity\\.xml"));
        if (files == null) return;
        Set<Object> realDeviceIds = new HashSet<>(target.getSharedPreferences("chatapp_device_identity", Context.MODE_PRIVATE)
                .getAll().values());
        for (File file : files) {
            String name = file.getName();
            String namespace = name.substring(0, name.length() - "chatapp_device_identity.xml".length());
            Context isolated = new ContextWrapper(target) {
                @Override public Context getApplicationContext() { return this; }
                @Override public SharedPreferences getSharedPreferences(String key, int mode) {
                    return super.getSharedPreferences(namespace + key, mode);
                }
            };
            SharedPreferences preferences = isolated.getSharedPreferences("chatapp_device_identity", Context.MODE_PRIVATE);
            DeviceIdentityManager manager = new DeviceIdentityManager(isolated);
            for (var entry : preferences.getAll().entrySet()) {
                if (!entry.getKey().startsWith("registration_device_id_") || !(entry.getValue() instanceof String value)) continue;
                require(!realDeviceIds.contains(value), "Test device identity overlaps a real account.");
                manager.forgetDevice(UUID.fromString(value));
            }
            target.deleteSharedPreferences(namespace + "chatapp_device_identity");
            target.deleteSharedPreferences(namespace + "chatapp_pending_registration");
        }
    }

    private interface CheckedAction { void run() throws Exception; }

    private static void onMain(Instrumentation instrumentation, CheckedAction action) throws Exception {
        Throwable[] failure = {null};
        instrumentation.runOnMainSync(() -> {
            try { action.run(); } catch (Throwable error) { failure[0] = error; }
        });
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    private static Set<String> deviceAliases(KeyStore store) throws Exception {
        Set<String> result = new HashSet<>();
        for (String alias : Collections.list(store.aliases())) {
            if (alias.startsWith("chatapp.ecdh.v1.") || alias.startsWith("chatapp.sign.v1.")) result.add(alias);
        }
        return result;
    }

    private static View find(View root, String text) {
        if (root instanceof TextView candidate && text.contentEquals(candidate.getText())) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static ImageView spinner(View root) {
        if (root instanceof ImageView image && image.getDrawable() instanceof Animatable) return image;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                ImageView found = spinner(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
