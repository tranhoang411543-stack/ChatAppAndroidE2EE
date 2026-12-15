package com.chatapp.android.test;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.util.Base64;

import com.chatapp.android.crypto.AccountIdentityManager;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.ConversationKeyStore;
import com.chatapp.android.storage.SecureSessionStore;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Debug-test-only bridge: uses the signed-in app session and Keystore without exporting them. */
public final class DemoSeedInstrumentation extends Instrumentation {
    private static final int SIDE_COUNT = 28;
    private Bundle arguments;
    private SecureSessionStore sessions;
    private ApiClient api;
    private Session session;
    private DeviceIdentityManager.DeviceIdentity identity;
    private ConversationKeyManager conversationKeys;
    private JSONArray dialogues;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments == null ? new Bundle() : arguments;
        start();
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        try {
            verifyLocalBuild();
            Context context = getTargetContext();
            sessions = new SecureSessionStore(context);
            session = sessions.readOrNull();
            UUID expectedUser = UUID.fromString(required("userId"));
            String expectedEmail = new String(Base64.decode(required("email64"), Base64.URL_SAFE | Base64.NO_WRAP),
                    StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            if (session == null || !expectedUser.equals(session.userId())) {
                throw new IllegalStateException("The selected device is not signed in to the requested account.");
            }
            api = new ApiClient(context, sessions);
            Models.Profile profile = request(callback -> api.profile(callback));
            if (profile == null || !expectedUser.equals(profile.id) || profile.email == null
                    || !expectedEmail.equals(profile.email.trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException("The signed-in account does not match the requested email.");
            }
            DeviceIdentityManager identities = new DeviceIdentityManager(context);
            verifyExistingDeviceKeys(context, session.deviceId());
            identity = identities.getOrCreate();
            if (!session.deviceId().equals(identity.deviceId())) {
                throw new IllegalStateException("The signed-in device key is unavailable.");
            }
            AccountIdentityManager accounts = new AccountIdentityManager(context);
            if (accounts.load(session.userId()) == null) {
                throw new IllegalStateException("The account encryption key is unavailable on this device.");
            }
            DeviceTrustStore trust = new DeviceTrustStore(context);
            conversationKeys = new ConversationKeyManager(context, api, identities, accounts, trust, new ConversationKeyStore(context));
            dialogues = new JSONArray(new String(assetBytes("demo_seed_dialogues.json"), StandardCharsets.UTF_8));
            if (dialogues.length() == 0) throw new IllegalStateException("Demo conversations are unavailable.");
            String mode = required("mode");
            if ("accept".equals(mode)) acceptFriends(parseIds(required("ids")));
            else if ("request".equals(mode)) sendFriendRequests(parseIds(required("ids")));
            else if ("send".equals(mode)) sendReplies(parseIds(required("ids")), Integer.parseInt(required("count")));
            else if ("check".equals(mode)) verifyNodeInterop(getContext());
            else throw new IllegalArgumentException("Unsupported demo action.");
            report.putString("status", "PASS");
            report.putString("stream", "PASS: local demo action completed.\n");
            finish(Activity.RESULT_OK, report);
        } catch (Exception failure) {
            report.putString("status", "FAIL");
            report.putString("stream", "FAIL: " + safeMessage(failure) + "\n");
            finish(Activity.RESULT_CANCELED, report);
        } finally {
            if (api != null) api.close();
        }
    }

    private void verifyLocalBuild() throws Exception {
        Class<?> buildConfig = getTargetContext().getClassLoader().loadClass("com.chatapp.android.BuildConfig");
        URI base = URI.create((String) buildConfig.getField("API_BASE_URL").get(null));
        String host = base.getHost();
        if (!buildConfig.getField("ALLOW_CLEARTEXT_LOCAL_API").getBoolean(null) || !"http".equals(base.getScheme())
                || base.getPort() != 8080 || host == null
                || !("10.0.2.2".equals(host) || "127.0.0.1".equals(host) || "localhost".equals(host))) {
            throw new IllegalStateException("A debug app configured for the local backend is required.");
        }
    }

    static void verifyExistingDeviceKeys(Context context, UUID deviceId) throws Exception {
        String stored = context.getSharedPreferences("chatapp_device_identity", Context.MODE_PRIVATE)
                .getString("device_id", null);
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (!deviceId.toString().equals(stored)
                || !keyStore.containsAlias("chatapp.ecdh.v1." + deviceId)
                || !keyStore.containsAlias("chatapp.sign.v1." + deviceId)) {
            throw new IllegalStateException("The existing device identity is unavailable.");
        }
    }

    static void verifyNodeInterop(Context context) throws Exception {
        UnifiedChatFixture.verify(context);
    }

    private void acceptFriends(List<UUID> ids) throws Exception {
        Set<UUID> accepted = new HashSet<>();
        List<Models.Friend> friends = request(callback -> api.friends(callback));
        for (Models.Friend friend : friends) accepted.add(friend.userId);
        Set<UUID> incoming = new HashSet<>();
        List<Models.Friend> requests = request(callback -> api.incomingFriendRequests(callback));
        for (Models.Friend friend : requests) incoming.add(friend.userId);
        int completed = 0;
        for (UUID id : ids) {
            requireCurrentSession();
            if (!accepted.contains(id)) {
                if (!incoming.contains(id)) throw new IllegalStateException("A demo friend request is missing.");
                DemoSeedInstrumentation.<Void>request(callback -> api.friendAction(id, "accept", session.userId().toString(), callback));
            }
            progress("Đã thiết lập bạn bè " + (++completed) + "/" + ids.size());
        }
    }

    private void sendFriendRequests(List<UUID> ids) throws Exception {
        int completed = 0;
        for (UUID id : ids) {
            requireCurrentSession();
            DemoSeedInstrumentation.<Void>request(callback -> api.friendAction(id, "request", session.userId().toString(), callback));
            progress("Đã gửi lời mời " + (++completed) + "/" + ids.size());
        }
    }

    private void sendReplies(List<UUID> ids, int count) throws Exception {
        if (count < 1 || count > SIDE_COUNT || ids.size() > 18) {
            throw new IllegalArgumentException("Invalid demo message count.");
        }
        List<Models.Conversation> conversations = request(callback -> api.conversations(callback));
        int completed = 0;
        for (UUID id : ids) {
            requireCurrentSession();
            Models.Conversation conversation = null;
            for (Models.Conversation candidate : conversations) {
                if (candidate.id.equals(id)) { conversation = candidate; break; }
            }
            if (conversation == null || !conversation.memberUserIds.contains(session.userId())
                    || !("DIRECT".equals(conversation.type) || "GROUP".equals(conversation.type))) {
                throw new IllegalStateException("A demo conversation is unavailable to this account.");
            }
            sendConversation(conversation, count);
            progress("Đã gửi phần tin của tài khoản trong " + (++completed) + "/" + ids.size() + " cuộc trò chuyện");
        }
    }

    private void sendConversation(Models.Conversation conversation, int count) throws Exception {
        List<Models.WireMessage> existing = request(callback -> api.latestMessages(conversation.id, 100, callback));
        Set<Integer> present = new HashSet<>();
        for (Models.WireMessage message : existing) {
            if (!session.userId().equals(message.senderUserId)) continue;
            byte[] key = request(callback -> conversationKeys.keyForId(conversation.id, message.keyId, identity, callback));
            try {
                String plain = MessageCrypto.decrypt(conversation.id, message.keyId,
                        message.senderDeviceId, message.clientMessageId, message.packetKind, message.attachmentIds,
                        message.nonce, message.ciphertext, key);
                if (!present.add(ownMessageIndex(conversation, message, plain))) throw new IllegalStateException("Duplicate demo message.");
            } finally { Arrays.fill(key, (byte) 0); }
        }
        int missing = 0;
        for (int index = 0; index < count; index++) if (!present.contains(index)) missing++;
        if (existing.size() + missing > SIDE_COUNT * 2) throw new IllegalStateException("Unexpected additional demo messages.");
        for (int index = 0; index < count; index++) {
            if (present.contains(index)) continue;
            requireCurrentSession();
            boolean attachment = index == 1 || index == 2;
            ConversationKeyManager.PreparedSend prepared = request(callback ->
                    conversationKeys.prepareSend(conversation, session.userId(), identity, attachment, callback));
            try (ConversationKeyManager.WriteKey key = prepared.key()) {
                String plain = attachment ? uploadAttachment(conversation, prepared, index == 1) : ownText(index, conversation.id);
                MessageCrypto.EncryptedPacket packet = MessageCrypto.encrypt(conversation.id, key.keyId(),
                        identity.deviceId(), prepared.messageId(), prepared.attachmentId(),
                        plain, prepared.nonces().get(0), key.bytes());
                DemoSeedInstrumentation.<Models.WireMessage>request(callback -> api.sendOutboxMessage(
                        session.userId().toString(), conversation.id, packet,
                        attachment ? List.of(prepared.attachmentId()) : List.of(), callback));
            }
        }
    }

    private String ownText(int index, UUID conversationId) throws Exception {
        int scenario = Integer.parseInt(conversationId.toString().substring(0, 2), 16) % dialogues.length();
        JSONArray messages = dialogues.getJSONObject(scenario).getJSONArray("own");
        if (messages.length() != SIDE_COUNT) throw new IllegalStateException("Invalid demo dialogue.");
        return messages.getString(index);
    }

    private int ownMessageIndex(Models.Conversation conversation, Models.WireMessage message, String plain) throws Exception {
        if ("TEXT".equals(message.packetKind)) {
            for (int index = 0; index < SIDE_COUNT; index++) {
                if (index != 1 && index != 2 && ownText(index, conversation.id).equals(plain)) return index;
            }
        } else if ("ATTACHMENT".equals(message.packetKind)) {
            JSONObject metadata = new JSONObject(plain);
            JSONArray files = metadata.getJSONArray("files");
            if ("attachment".equals(metadata.optString("kind")) && files.length() == 1 && message.attachmentIds.size() == 1) {
                JSONObject file = files.getJSONObject(0);
                if (message.attachmentIds.get(0).toString().equals(file.getString("attachmentId"))) {
                    if ("image/jpeg".equals(file.getString("mimeType"))) return 1;
                    if ("text/plain".equals(file.getString("mimeType"))) return 2;
                }
            }
        }
        throw new IllegalStateException("Unexpected demo history.");
    }

    private byte[] assetBytes(String name) throws Exception {
        return assetBytes(getContext(), name);
    }

    private static byte[] assetBytes(Context context, String name) throws Exception {
        try (InputStream input = context.getAssets().open(name); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int read; (read = input.read(buffer)) != -1;) output.write(buffer, 0, read);
            return output.toByteArray();
        }
    }

    static void verifyFixtureAssets(Context context) throws Exception {
        JSONArray scenarios = new JSONArray(new String(assetBytes(context, "demo_seed_dialogues.json"), StandardCharsets.UTF_8));
        if (scenarios.length() == 0) throw new IllegalStateException("Demo conversations are missing.");
        for (int index = 0; index < scenarios.length(); index++) {
            JSONObject scenario = scenarios.getJSONObject(index);
            if (scenario.getJSONArray("peer").length() != SIDE_COUNT || scenario.getJSONArray("own").length() != SIDE_COUNT) {
                throw new IllegalStateException("Demo dialogue length differs from the script.");
            }
        }
        byte[] image = assetBytes(context, "demo_seed_sample.jpg");
        if (image.length < 4 || (image[0] & 0xff) != 0xff || (image[1] & 0xff) != 0xd8) {
            throw new IllegalStateException("Demo attachment image is invalid.");
        }
    }

    private String uploadAttachment(Models.Conversation conversation, ConversationKeyManager.PreparedSend prepared,
            boolean image) throws Exception {
        UUID id = prepared.attachmentId();
        ConversationKeyManager.WriteKey key = prepared.key();
        byte[] plain = image ? assetBytes("demo_seed_sample.jpg")
                : "Ghi chú của mình\nMình đã xem thông tin và sẽ trao đổi thêm với mọi người.\n".getBytes(StandardCharsets.UTF_8);
        try {
            byte[] nonce = Base64Url.decode(prepared.nonces().get(1));
            byte[] ciphertext = MessageCrypto.aesGcmEncrypt(key.bytes(), nonce, MessageCrypto.fileChunkAad(
                    conversation.id, key.keyId(), identity.deviceId(), id, 0), plain);
            byte[] wire = new byte[nonce.length + ciphertext.length];
            System.arraycopy(nonce, 0, wire, 0, nonce.length);
            System.arraycopy(ciphertext, 0, wire, nonce.length, ciphertext.length);
            String digest = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(wire));
            String accountId = session.userId().toString();
            DemoSeedInstrumentation.<Void>request(callback -> api.initiateAttachment(conversation.id, id, key.keyId(),
                    prepared.messageId(), prepared.reservationId(), wire.length, 1, digest, accountId, callback));
            DemoSeedInstrumentation.<Void>request(callback -> api.uploadAttachmentChunk(id, 0, digest, wire, accountId, callback));
            DemoSeedInstrumentation.<Void>request(callback -> api.finalizeAttachment(id, accountId, callback));
            JSONObject file = new JSONObject().put("attachmentId", id.toString()).put("name", image ? "anh_cua_minh.jpg" : "ghi_chu_cua_minh.txt")
                    .put("mimeType", image ? "image/jpeg" : "text/plain").put("originalSize", plain.length)
                    .put("chunkCount", 1).put("ciphertextSha256", digest);
            return new JSONObject().put("kind", "attachment").put("files", new JSONArray().put(file)).toString();
        } finally { Arrays.fill(plain, (byte) 0); }
    }

    private void requireCurrentSession() {
        Session current = sessions.readOrNull();
        if (current == null || !session.userId().equals(current.userId())
                || !session.deviceId().equals(current.deviceId())) {
            throw new IllegalStateException("The signed-in account changed while creating the demo.");
        }
    }

    private String required(String key) {
        String value = arguments.getString(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing demo input: " + key);
        return value;
    }

    private static List<UUID> parseIds(String raw) {
        List<UUID> ids = new ArrayList<>();
        Set<UUID> unique = new HashSet<>();
        for (String value : raw.split(",")) {
            UUID id = UUID.fromString(value);
            if (!unique.add(id)) throw new IllegalArgumentException("Duplicate demo identifier.");
            ids.add(id);
        }
        if (ids.isEmpty() || ids.size() > 18) throw new IllegalArgumentException("Invalid demo identifier count.");
        return ids;
    }

    private interface Request<T> { void start(ApiClient.Callback<T> callback); }
    private static <T> T request(Request<T> request) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<ApiClient.ApiFailure> failure = new AtomicReference<>();
        request.start(new ApiClient.Callback<>() {
            @Override public void onSuccess(T result) { value.set(result); done.countDown(); }
            @Override public void onFailure(ApiClient.ApiFailure error) { failure.set(error); done.countDown(); }
        });
        if (!done.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("A local API request timed out.");
        if (failure.get() != null) throw new DemoRequestException(failure.get().code());
        return value.get();
    }

    private static final class DemoRequestException extends Exception {
        final String code;
        DemoRequestException(String code) { super("A local API request failed: " + code); this.code = code; }
    }

    private static String safeMessage(Exception failure) {
        String message = failure.getMessage();
        return message == null ? failure.getClass().getSimpleName() : message.replaceAll("[\\r\\n]", " ");
    }

    private void progress(String message) {
        Bundle status = new Bundle();
        status.putString("progress", message);
        sendStatus(0, status);
    }
}
