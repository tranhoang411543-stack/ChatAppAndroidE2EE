package com.chatapp.android.test;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.chatapp.android.MainActivity;
import com.chatapp.android.R;
import com.chatapp.android.crypto.AccountIdentityManager;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceSwitchKeyTransfer;
import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import org.json.JSONObject;

import java.security.MessageDigest;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;

/** Uses disposable account/device IDs and actual Android Keystore keys for the QR protocol. */
public final class DeviceSwitchQrInstrumentation {
    private DeviceSwitchQrInstrumentation() { }

    public static void run(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        DeviceIdentityManager devices = new DeviceIdentityManager(context);
        AccountIdentityManager accounts = new AccountIdentityManager(context);
        UUID userId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        DeviceIdentityManager.DeviceIdentity source = null, target = null, other = null;
        DeviceSwitchKeyTransfer.QrOffer offer = null;
        byte[] privateKey = null;
        try {
            source = devices.createFreshForAccount("qr-test-source-" + UUID.randomUUID());
            target = devices.createFreshForAccount("qr-test-target-" + UUID.randomUUID());
            other = devices.createFreshForAccount("qr-test-other-" + UUID.randomUUID());
            accounts.loadOrCreate(userId);
            byte[] publicKey = accounts.publicKey(userId);
            privateKey = accounts.exportPrivateKey(userId);
            String token = DeviceSwitchKeyTransfer.newPairingToken();
            offer = DeviceSwitchKeyTransfer.createQrOffer(userId, token, System.currentTimeMillis() + 60_000,
                    source, devices, accounts);
            require(!offer.qrValue.contains(Base64Url.encode(privateKey)), "QR exposed the account private key.");
            Models.RemoteDevice sourceBundle = remote(userId, source);
            Models.DeviceSwitchStatus expected = new Models.DeviceSwitchStatus("WAITING_SOURCE_APPROVAL",
                    userId, target.deviceId(), requestId, sourceBundle, Base64Url.encode(publicKey), 1, false, false);
            require(token.equals(DeviceSwitchKeyTransfer.validateQrOffer(offer.qrValue, expected)), "QR token mismatch.");
            Models.PendingDeviceSync pending = new Models.PendingDeviceSync(target.deviceId(), requestId,
                    target.keyVersion(), "fixture", target.fingerprint(), Base64Url.encode(target.agreementPublicKey()),
                    Base64Url.encode(target.signingPublicKey()), Base64Url.encode(target.publicKeySignature()),
                    "", "", null, null);
            String envelope = DeviceSwitchKeyTransfer.wrapQrOfferKey(offer, userId, pending, source, devices);
            require(!envelope.contains(Base64Url.encode(privateKey)), "Relay exposed the account private key.");
            String qr = offer.qrValue;

            JSONObject tamperedQr = new JSONObject(qr);
            tamperedQr.put("token", DeviceSwitchKeyTransfer.newPairingToken());
            expectFailure(() -> DeviceSwitchKeyTransfer.validateQrOffer(tamperedQr.toString(), expected));
            JSONObject expiredQr = new JSONObject(qr);
            expiredQr.put("expiresAt", System.currentTimeMillis() - 1);
            expectFailure(() -> DeviceSwitchKeyTransfer.validateQrOffer(expiredQr.toString(), expected));
            JSONObject alteredEnvelope = new JSONObject(envelope);
            alteredEnvelope.put("nonce", Base64Url.encode(new byte[12]));
            DeviceIdentityManager.DeviceIdentity finalTarget = target;
            expectFailure(() -> DeviceSwitchKeyTransfer.importQrOffer(offerValue(tamperedQr), envelope,
                    expected, finalTarget, devices, accounts));
            expectFailure(() -> DeviceSwitchKeyTransfer.importQrOffer(qr,
                    alteredEnvelope.toString(), expected, finalTarget, devices, accounts));
            DeviceIdentityManager.DeviceIdentity wrongTarget = other;
            expectFailure(() -> DeviceSwitchKeyTransfer.importQrOffer(qr,
                    envelope, expected, wrongTarget, devices, accounts));

            accounts.clear(userId); // The following import must really restore the disposable key.
            String proof = DeviceSwitchKeyTransfer.importQrOffer(qr, envelope, expected, target, devices, accounts);
            require(MessageDigest.isEqual(publicKey, accounts.publicKey(userId)), "Account key did not survive transfer.");
            require(DeviceIdentityManager.verifySignature(publicKey,
                    DeviceSwitchKeyTransfer.proofPayload(requestId, userId, target.deviceId()), Base64Url.decode(proof)),
                    "Transferred key proof is invalid.");
            checkOtpAndQrUi(instrumentation, qr);
        } finally {
            if (privateKey != null) Arrays.fill(privateKey, (byte) 0);
            if (offer != null) offer.close();
            accounts.clear(userId);
            if (source != null) devices.forgetDevice(source.deviceId());
            if (target != null) devices.forgetDevice(target.deviceId());
            if (other != null) devices.forgetDevice(other.deviceId());
        }
    }

    private static Models.RemoteDevice remote(UUID userId, DeviceIdentityManager.DeviceIdentity identity) {
        return new Models.RemoteDevice(identity.deviceId(), userId, identity.keyVersion(), identity.fingerprint(),
                Base64Url.encode(identity.agreementPublicKey()), Base64Url.encode(identity.signingPublicKey()),
                Base64Url.encode(identity.publicKeySignature()));
    }

    private static String offerValue(JSONObject object) { return object.toString(); }

    private static void checkOtpAndQrUi(Instrumentation instrumentation, String qr) throws Exception {
        Intent intent = new Intent(instrumentation.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(intent);
        instrumentation.waitForIdleSync();
        Throwable[] failure = {null};
        instrumentation.runOnMainSync(() -> {
            try {
                Field challenge = MainActivity.class.getDeclaredField("sourceQrChallenge");
                challenge.setAccessible(true);
                Method renderOtp = MainActivity.class.getDeclaredMethod("renderDeviceSwitchOtp", LinearLayout.class);
                renderOtp.setAccessible(true);
                for (String method : new String[] {"TOTP", "EMAIL"}) {
                    challenge.set(activity, new ApiClient.DeviceSwitchQrChallenge(UUID.randomUUID(), method));
                    LinearLayout content = new LinearLayout(activity);
                    content.setOrientation(LinearLayout.VERTICAL);
                    renderOtp.invoke(activity, content);
                    ArrayList<String> labels = new ArrayList<>();
                    collectLabels(content, labels);
                    require(labels.contains("Xác nhận"), "OTP confirmation is missing.");
                    require(labels.stream().anyMatch(value -> value.contains(
                            "TOTP".equals(method) ? "ứng dụng xác thực" : "email")), "OTP instructions are wrong.");
                    require(findButton(content, "Xác nhận") != null, "OTP confirmation control is missing.");
                }
                Method createBitmap = MainActivity.class.getDeclaredMethod("createQrBitmap", String.class, int.class);
                createBitmap.setAccessible(true);
                Bitmap bitmap = (Bitmap) createBitmap.invoke(activity, qr, 560);
                int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
                bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
                BinaryBitmap encoded = new BinaryBitmap(new HybridBinarizer(
                        new RGBLuminanceSource(bitmap.getWidth(), bitmap.getHeight(), pixels)));
                require(qr.equals(new QRCodeReader().decode(encoded).getText()), "Generated QR cannot be decoded.");
                Field qrBitmap = MainActivity.class.getDeclaredField("deviceSwitchQrBitmap");
                qrBitmap.setAccessible(true);
                qrBitmap.set(activity, bitmap);
                LinearLayout content = new LinearLayout(activity);
                content.setOrientation(LinearLayout.VERTICAL);
                Method renderQr = MainActivity.class.getDeclaredMethod("renderDeviceSwitchQr", LinearLayout.class);
                renderQr.setAccessible(true);
                renderQr.invoke(activity, content);
                ArrayList<String> labels = new ArrayList<>();
                collectLabels(content, labels);
                require(labels.contains("Quét mã QR trên thiết bị mới"), "QR instructions are missing.");
                require(labels.stream().noneMatch(value -> value.contains("khóa thiết lập")), "Setup key is visible.");
                ImageView image = findQrImage(content);
                require(image != null && image.getDrawable() != null, "QR image is missing.");
                int expectedSize = Math.round(256 * activity.getResources().getDisplayMetrics().density);
                require(image.getLayoutParams().width == expectedSize && image.getLayoutParams().height == expectedSize,
                        "QR does not match the TOTP setup size.");
                qrBitmap.set(activity, null);
                bitmap.recycle();
                challenge.set(activity, null);

                Class<?> authScreen = Class.forName(MainActivity.class.getName() + "$AuthScreen");
                Method showAuth = MainActivity.class.getDeclaredMethod("showAuth", authScreen);
                showAuth.setAccessible(true);
                showAuth.invoke(activity, enumValue(authScreen, "DEVICE_SWITCH_PROGRESS"));
                assertLoadingScreen(activity, "Đang thiết lập khóa thiết bị");

                Class<?> destination = Class.forName(MainActivity.class.getName() + "$ProfileDestination");
                Method showSourceLoading = MainActivity.class.getDeclaredMethod(
                        "showSourceDeviceSwitchLoading", destination, String.class);
                showSourceLoading.setAccessible(true);
                showSourceLoading.invoke(activity, enumValue(destination, "DEVICE_SYNC_PROGRESS"), "Đang chuyển khóa thiết bị");
                assertLoadingScreen(activity, "Đang chuyển khóa thiết bị");
            } catch (Throwable exception) {
                failure[0] = exception;
            }
        });
        activity.finish();
        if (failure[0] != null) throw new AssertionError("Device switch UI check failed.", failure[0]);
    }

    private static void collectLabels(View view, ArrayList<String> labels) {
        if (view instanceof TextView text) labels.add(text.getText().toString());
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) collectLabels(group.getChildAt(index), labels);
        }
    }

    private static Object enumValue(Class<?> type, String name) {
        for (Object value : type.getEnumConstants()) {
            if (((Enum<?>) value).name().equals(name)) return value;
        }
        throw new AssertionError("Missing screen " + name);
    }

    private static void assertLoadingScreen(MainActivity activity, String description) {
        ViewGroup root = activity.findViewById(R.id.app_root);
        // The outgoing screen remains attached temporarily during the normal transition animation.
        View incoming = root.getChildAt(0);
        ArrayList<String> labels = new ArrayList<>();
        collectLabels(incoming, labels);
        require(labels.size() == 1 && labels.contains(description), "Loading screen has unexpected text: " + labels);
        require(findLoadingSpinner(incoming), "Loading screen spinner is missing or has the wrong size.");
    }

    private static boolean findLoadingSpinner(View view) {
        if (view instanceof ImageView image && image.getDrawable() instanceof android.graphics.drawable.Animatable) {
            int expected = Math.round(128 * image.getResources().getDisplayMetrics().density);
            return image.getLayoutParams().width == expected && image.getLayoutParams().height == expected;
        }
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                if (findLoadingSpinner(group.getChildAt(index))) return true;
            }
        }
        return false;
    }

    private static Button findButton(View view, String label) {
        if (view instanceof Button button && label.contentEquals(button.getText())) return button;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                Button found = findButton(group.getChildAt(index), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static ImageView findQrImage(View view) {
        if (view instanceof ImageView image && image.getContentDescription() != null
                && "Mã QR mã hóa khóa tài khoản cho thiết bị mới".contentEquals(image.getContentDescription())) return image;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                ImageView found = findQrImage(group.getChildAt(index));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectFailure(ThrowingRunnable work) throws Exception {
        try {
            work.run();
        } catch (Exception expected) {
            return;
        }
        throw new AssertionError("Invalid transfer was accepted.");
    }

    private interface ThrowingRunnable { void run() throws Exception; }
}
