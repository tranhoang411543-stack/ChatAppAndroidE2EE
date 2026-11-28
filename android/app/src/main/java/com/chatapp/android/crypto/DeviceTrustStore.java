package com.chatapp.android.crypto;

import android.content.Context;
import android.content.SharedPreferences;
import com.chatapp.android.model.Models;
import java.security.GeneralSecurityException;
import java.util.List;

/**
 * Trust-on-first-use (TOFU) pinning for public device fingerprints. It does not replace a
 * QR/out-of-band verification ceremony, but it detects a later backend key substitution.
 */
public final class DeviceTrustStore {
    private static final String PREFERENCES = "chatapp_device_trust";
    private static final String PREFIX = "fingerprint.";
    private final SharedPreferences preferences;

    public DeviceTrustStore(Context context) {
        preferences = context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    /** Returns how many previously unseen remote fingerprints were pinned. */
    public synchronized int verifyAndPin(
            DeviceIdentityManager.DeviceIdentity ownIdentity,
            List<Models.RemoteDevice> remoteDevices) {
        SharedPreferences.Editor editor = preferences.edit();
        int newlyPinned = 0;
        for (Models.RemoteDevice device : remoteDevices) {
            try {
                DeviceIdentityManager.verifyRemoteBundle(device);
            } catch (GeneralSecurityException exception) {
                throw new SecurityException("Chữ ký khóa thiết bị không hợp lệ.", exception);
            }
            if (device.deviceId.equals(ownIdentity.deviceId())) {
                if (!ownIdentity.fingerprint().equals(device.fingerprint)) {
                    throw new SecurityException("Public key of this device does not match Android Keystore.");
                }
                continue;
            }
            String preferenceKey = PREFIX + device.deviceId;
            String known = preferences.getString(preferenceKey, null);
            if (known == null) {
                editor.putString(preferenceKey, device.fingerprint);
                newlyPinned++;
            } else if (!known.equals(device.fingerprint)) {
                throw new SecurityException("Fingerprint của một thiết bị thành viên đã thay đổi. Dừng gửi để xác minh thủ công.");
            }
        }
        if (newlyPinned > 0 && !editor.commit()) {
            throw new SecurityException("Không thể lưu fingerprint thiết bị để bảo vệ cuộc trò chuyện.");
        }
        return newlyPinned;
    }
}
