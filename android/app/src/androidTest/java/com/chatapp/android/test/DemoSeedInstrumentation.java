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
import com.chatapp.android.crypto.FriendshipKeyManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.ConversationKeyStore;
import com.chatapp.android.storage.FriendshipKeyStore;
import com.chatapp.android.storage.SecureSessionStore;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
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
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
    private FriendshipKeyManager friendshipKeys;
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
            conversationKeys = new ConversationKeyManager(api, identities, trust, new ConversationKeyStore(context));
            friendshipKeys = new FriendshipKeyManager(api, identities, accounts, trust,
                    new FriendshipKeyStore(context), conversationKeys);
            dialogues = new JSONArray(new String(assetBytes("demo_seed_dialogues.json"), StandardCharsets.UTF_8));
            if (dialogues.length() == 0) throw new IllegalStateException("Demo conversations are unavailable.");
            String mode = required("mode");
            if ("accept".equals(mode)) acceptFriends(parseIds(required("ids")));
            else if ("request".equals(mode)) sendFriendRequests(parseIds(required("ids")));
            else if ("send".equals(mode)) sendReplies(parseIds(required("ids")), Integer.parseInt(required("count")));
            else if ("check".equals(mode)) verifyNodeInterop();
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

    private static void verifyExistingDeviceKeys(Context context, UUID deviceId) throws Exception {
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

    static void verifyNodeInterop() throws Exception {
        try {
            ApiClient.class.getMethod("friendAction", UUID.class, String.class, String.class, ApiClient.Callback.class);
            ApiClient.class.getMethod("initiateAttachment", UUID.class, UUID.class, long.class, long.class, int.class,
                    String.class, int.class, List.class, String.class, ApiClient.Callback.class);
            ApiClient.class.getMethod("uploadAttachmentChunk", UUID.class, int.class, String.class, byte[].class,
                    String.class, ApiClient.Callback.class);
            ApiClient.class.getMethod("finalizeAttachment", UUID.class, String.class, ApiClient.Callback.class);
            ApiClient.class.getMethod("attachmentManifest", UUID.class, String.class, ApiClient.Callback.class);
            ApiClient.class.getMethod("sendOutboxMessage", String.class, UUID.class, MessageCrypto.EncryptedPacket.class,
                    List.class, ApiClient.Callback.class);
        } catch (NoSuchMethodException staleApp) {
            throw new IllegalStateException("Cần cập nhật ứng dụng debug trên thiết bị trước khi tạo dữ liệu mẫu.");
        }
        byte[] root = Base64Url.decode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8");
        UUID conversation = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID sender = UUID.fromString("22222222-2222-4222-8222-222222222222");
        UUID message = UUID.fromString("33333333-3333-4333-8333-333333333333");
        try {
            String group = MessageCrypto.decryptConversationPayload(root, conversation, sender, message, 1, "TEXT",
                    "AgICAgICAgICAgIC", "26unvaTAY8Y5p1K301zfTo42veP_Jyq3zsutKy-6VZuPMjG6ZXiD");
            String direct = MessageCrypto.decryptDirectConversationPayload(root, conversation, sender, message, 1, "TEXT",
                    "AwMDAwMDAwMDAwMD", "c6LVmTFfw57yyAEDHVX1Nw854x6aywoSkL_0ADoepGmXEvLStSpL");
            if (!"Mã hóa tương thích".equals(group) || !group.equals(direct)) {
                throw new IllegalStateException("Demo encryption is incompatible with the Android app.");
            }
            UUID attachment = ownAttachmentId(conversation, 1);
            if (!"52c0ca89-147c-413c-a563-98ef90031aca".equals(attachment.toString())) {
                throw new IllegalStateException("Demo attachment identity is incompatible with the script.");
            }
            byte[] wire = attachmentWire(conversation, 1, attachment, root,
                    "synthetic-demo-attachment".getBytes(StandardCharsets.UTF_8));
            if (!"_x7vnTrD_pQUeprTuWTC74yxNj6FfyG2CgxutyPE-dRx4f7REG7zgYvnkywELdK4tWaF0aQ".equals(Base64Url.encode(wire))) {
                throw new IllegalStateException("Demo attachment encryption is incompatible with the script.");
            }
        } finally {
            Arrays.fill(root, (byte) 0);
        }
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
            byte[] key = friendshipKey(id);
            Arrays.fill(key, (byte) 0);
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
        byte[] root = conversationKey(conversation);
        try {
            List<Models.WireMessage> existing = request(callback -> api.latestMessages(conversation.id, 100, callback));
            Set<Integer> present = new HashSet<>();
            for (Models.WireMessage message : existing) {
                if (!session.userId().equals(message.senderUserId)) continue;
                String plain = decrypt(conversation, root, message);
                int index = ownMessageIndex(conversation, message, plain);
                if (!present.add(index)) {
                    throw new IllegalStateException("A demo conversation contains unexpected target messages.");
                }
            }
            int missing = 0;
            for (int index = 0; index < count; index++) if (!present.contains(index)) missing++;
            if (existing.size() + missing > SIDE_COUNT * 2) {
                throw new IllegalStateException("A demo conversation already contains extra messages.");
            }
            for (int index = 0; index < count; index++) {
                if (present.contains(index)) continue;
                requireCurrentSession();
                if (index == 1 || index == 2) {
                    sendAttachment(conversation, root, index);
                    continue;
                }
                String plain = ownText(index, conversation.id);
                MessageCrypto.EncryptedPacket packet = "DIRECT".equals(conversation.type)
                        ? MessageCrypto.encryptDirectConversationPayload(identity.deviceId(), conversation.id,
                                conversation.membershipVersion, "TEXT", plain, root)
                        : MessageCrypto.encryptConversationPayload(identity.deviceId(), conversation.id,
                                conversation.membershipVersion, "TEXT", plain, root);
                DemoSeedInstrumentation.<Models.WireMessage>request(callback ->
                        api.sendOutboxMessage(session.userId().toString(), conversation.id, packet, callback));
            }
        } finally {
            Arrays.fill(root, (byte) 0);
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
                for (int index : new int[] {1, 2}) {
                    UUID id = ownAttachmentId(conversation.id, index);
                    if (id.equals(message.attachmentIds.get(0)) && id.toString().equals(files.getJSONObject(0).optString("attachmentId"))) return index;
                }
            }
        }
        throw new IllegalStateException("A demo conversation contains an unexpected target message.");
    }

    private static UUID ownAttachmentId(UUID conversationId, int index) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(
                ("chatapp-demo-v3|own-attachment|" + conversationId + "|" + index).getBytes(StandardCharsets.UTF_8));
        hash[6] = (byte) ((hash[6] & 15) | 64);
        hash[8] = (byte) ((hash[8] & 63) | 128);
        ByteBuffer bytes = ByteBuffer.wrap(hash);
        return new UUID(bytes.getLong(), bytes.getLong());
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

    private static byte[] attachmentWire(UUID conversationId, long version, UUID id, byte[] root, byte[] plain) throws Exception {
        byte[] fileKey = MessageCrypto.deriveFileKey(root, conversationId, id, version);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(root, "HmacSHA256"));
            mac.update(("chatapp-demo-v3|own-attachment-nonce|" + id + "|").getBytes(StandardCharsets.UTF_8));
            byte[] nonce = Arrays.copyOf(mac.doFinal(MessageDigest.getInstance("SHA-256").digest(plain)), 12);
            byte[] encrypted = MessageCrypto.aesGcmEncrypt(fileKey, nonce, MessageCrypto.fileChunkAad(id, version, 0), plain);
            byte[] wire = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, wire, 0, nonce.length);
            System.arraycopy(encrypted, 0, wire, nonce.length, encrypted.length);
            return wire;
        } finally { Arrays.fill(fileKey, (byte) 0); }
    }

    private void sendAttachment(Models.Conversation conversation, byte[] root, int index) throws Exception {
        UUID id = ownAttachmentId(conversation.id, index);
        boolean image = index == 1;
        byte[] plain = image ? assetBytes("demo_seed_sample.jpg")
                : "Ghi chú của mình\nMình đã xem thông tin và sẽ trao đổi thêm với mọi người.\n".getBytes(StandardCharsets.UTF_8);
        try {
            byte[] wire = attachmentWire(conversation.id, conversation.membershipVersion, id, root, plain);
            String digest = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(wire));
            String accountId = session.userId().toString();
            int protocol = "DIRECT".equals(conversation.type) ? MessageCrypto.DIRECT_PROTOCOL_VERSION : MessageCrypto.PROTOCOL_VERSION;
            try {
                DemoSeedInstrumentation.<Void>request(callback -> api.initiateAttachment(conversation.id, id,
                        conversation.membershipVersion, wire.length, 1, digest, protocol, List.of(), accountId, callback));
            } catch (DemoRequestException failure) {
                if (!"ATTACHMENT_ID_ALREADY_USED".equals(failure.code)) throw failure;
            }
            try {
                requireCurrentSession();
                DemoSeedInstrumentation.<Void>request(callback -> api.uploadAttachmentChunk(id, 0, digest, wire, accountId, callback));
                DemoSeedInstrumentation.<Void>request(callback -> api.finalizeAttachment(id, accountId, callback));
            } catch (DemoRequestException failure) {
                if (!"ATTACHMENT_NOT_UPLOADABLE".equals(failure.code)) throw failure;
                Models.AttachmentManifest existing = request(callback -> api.attachmentManifest(id, accountId, callback));
                if (!conversation.id.equals(existing.conversationId) || !identity.deviceId().equals(existing.uploaderDeviceId)
                        || !digest.equals(existing.ciphertextSha256)) throw new IllegalStateException("Existing demo attachment differs.");
            }
            JSONObject file = new JSONObject().put("attachmentId", id.toString())
                    .put("name", image ? "anh_ky_niem.jpg" : "ghi_chu_cua_minh.txt")
                    .put("mimeType", image ? "image/jpeg" : "text/plain").put("originalSize", plain.length);
            String metadata = new JSONObject().put("kind", "attachment").put("files", new JSONArray().put(file)).toString();
            MessageCrypto.EncryptedPacket packet = "DIRECT".equals(conversation.type)
                    ? MessageCrypto.encryptDirectConversationPayload(identity.deviceId(), conversation.id, conversation.membershipVersion, "ATTACHMENT", metadata, root)
                    : MessageCrypto.encryptConversationPayload(identity.deviceId(), conversation.id, conversation.membershipVersion, "ATTACHMENT", metadata, root);
            requireCurrentSession();
            DemoSeedInstrumentation.<Models.WireMessage>request(callback -> api.sendOutboxMessage(accountId, conversation.id, packet, List.of(id), callback));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private String decrypt(Models.Conversation conversation, byte[] root, Models.WireMessage message) throws Exception {
        if ("DIRECT".equals(conversation.type) && message.protocolVersion == MessageCrypto.DIRECT_PROTOCOL_VERSION) {
            return MessageCrypto.decryptDirectConversationPayload(root, conversation.id, message.senderDeviceId,
                    message.clientMessageId, message.membershipVersion, message.packetKind, message.nonce, message.ciphertext);
        }
        if ("GROUP".equals(conversation.type) && message.protocolVersion == MessageCrypto.PROTOCOL_VERSION) {
            return MessageCrypto.decryptConversationPayload(root, conversation.id, message.senderDeviceId,
                    message.clientMessageId, message.membershipVersion, message.packetKind, message.nonce, message.ciphertext);
        }
        throw new IllegalStateException("A demo conversation has an unexpected encryption protocol.");
    }

    private byte[] friendshipKey(UUID friend) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<byte[]> value = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        friendshipKeys.ensureFriendshipKey(session.userId(), friend, identity, new FriendshipKeyManager.Callback() {
            @Override public void onSuccess(byte[] key) { value.set(key); done.countDown(); }
            @Override public void onFailure(ApiClient.ApiFailure error) { failure.set(error.code()); done.countDown(); }
        });
        if (!done.await(60, TimeUnit.SECONDS) || value.get() == null) {
            throw new IllegalStateException("Could not establish a demo friendship key: " + failure.get());
        }
        return value.get();
    }

    private byte[] conversationKey(Models.Conversation conversation) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<byte[]> value = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        ConversationKeyManager.Callback callback = new ConversationKeyManager.Callback() {
            @Override public void onSuccess(byte[] key) { value.set(key); done.countDown(); }
            @Override public void onFailure(ApiClient.ApiFailure error) { failure.set(error.code()); done.countDown(); }
        };
        if ("DIRECT".equals(conversation.type)) {
            friendshipKeys.ensureDirectConversationKey(conversation, session.userId(), identity,
                    new FriendshipKeyManager.Callback() {
                        @Override public void onSuccess(byte[] key) { value.set(key); done.countDown(); }
                        @Override public void onFailure(ApiClient.ApiFailure error) { failure.set(error.code()); done.countDown(); }
                    });
        } else {
            conversationKeys.ensureCurrent(conversation, session.userId(), identity, callback);
        }
        if (!done.await(60, TimeUnit.SECONDS) || value.get() == null) {
            throw new IllegalStateException("Could not load a demo conversation key: " + failure.get());
        }
        return value.get();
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
