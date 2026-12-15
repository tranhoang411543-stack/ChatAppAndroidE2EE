package com.chatapp.android.test;

import android.content.Context;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.ConversationKeyStore;
import com.chatapp.android.storage.SecureSessionStore;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Produces the new envelopes from the key already cached on this device. */
final class GroupKeyCutoverExport {
    private static final String CONTEXT = "chatapp|single-group-key-cutover|";

    private GroupKeyCutoverExport() {}

    static void export(Context app) throws Exception {
        Session session = new SecureSessionStore(app).readOrNull();
        if (session == null) throw new IllegalStateException("Sign in on the source device before preparing the cutover.");
        DemoSeedInstrumentation.verifyExistingDeviceKeys(app, session.deviceId());
        DeviceIdentityManager identities = new DeviceIdentityManager(app);
        DeviceIdentityManager.DeviceIdentity source = identities.getOrCreate();
        if (!source.deviceId().equals(session.deviceId())) throw new IllegalStateException("Unexpected source device.");

        File input = new File(app.getFilesDir(), "group-cutover-input.json");
        JSONArray groups = new JSONArray(new String(Files.readAllBytes(input.toPath()), StandardCharsets.UTF_8));
        if (groups.length() == 0) throw new IllegalArgumentException("Provide the groups to prepare.");
        ConversationKeyStore keys = new ConversationKeyStore(app);
        DeviceTrustStore trust = new DeviceTrustStore(app);
        JSONArray manifests = new JSONArray();
        for (int index = 0; index < groups.length(); index++) {
            JSONObject group = groups.getJSONObject(index);
            UUID conversationId = UUID.fromString(group.getString("conversationId"));
            UUID keyId = UUID.fromString(group.getString("keyId"));
            JSONArray inputDevices = group.getJSONArray("devices");
            if (inputDevices.length() < 1 || inputDevices.length() > 100) throw new IllegalArgumentException("Invalid recipients.");
            List<Models.RemoteDevice> devices = new ArrayList<>(inputDevices.length());
            List<MessageCrypto.RecipientDevice> recipients = new ArrayList<>(inputDevices.length());
            for (int deviceIndex = 0; deviceIndex < inputDevices.length(); deviceIndex++) {
                Models.RemoteDevice device = ApiClient.parseRemoteDevice(inputDevices.getJSONObject(deviceIndex));
                devices.add(device);
                recipients.add(device.toRecipientDevice());
            }
            trust.verifyAndPin(source, devices);
            byte[] key = keys.load(source.deviceId(), keyId);
            if (key == null) throw new IllegalStateException("The source device has not loaded the selected group key.");
            JSONArray wrapped = new JSONArray();
            try {
                List<MessageCrypto.KeyEnvelope> envelopes = MessageCrypto.wrapGroupKey(
                        key, identities, source, conversationId, keyId, recipients);
                for (int deviceIndex = 0; deviceIndex < envelopes.size(); deviceIndex++) {
                    MessageCrypto.KeyEnvelope envelope = envelopes.get(deviceIndex);
                    wrapped.put(new JSONObject()
                            .put("recipientDeviceId", envelope.recipientDeviceId().toString())
                            .put("fingerprint", devices.get(deviceIndex).fingerprint)
                            .put("hkdfSalt", envelope.hkdfSalt())
                            .put("nonce", envelope.nonce())
                            .put("encryptedContentKey", envelope.encryptedContentKey()));
                }
            } finally {
                Arrays.fill(key, (byte) 0);
            }
            String payload = new JSONObject().put("conversationId", conversationId.toString())
                    .put("keyId", keyId.toString()).put("senderDeviceId", source.deviceId().toString())
                    .put("recipientEnvelopes", wrapped).toString();
            manifests.put(new JSONObject()
                    .put("payload", Base64Url.encode(payload.getBytes(StandardCharsets.UTF_8)))
                    .put("signature", Base64Url.encode(identities.sign(source.deviceId(),
                            (CONTEXT + payload).getBytes(StandardCharsets.UTF_8)))));
        }
        File output = new File(app.getFilesDir(), "group-cutover-output.json");
        try (FileOutputStream stream = new FileOutputStream(output)) {
            stream.write(manifests.toString().getBytes(StandardCharsets.UTF_8));
        }
    }
}
