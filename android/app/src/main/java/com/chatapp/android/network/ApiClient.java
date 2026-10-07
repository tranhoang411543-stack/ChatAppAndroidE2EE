package com.chatapp.android.network;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.chatapp.android.BuildConfig;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.storage.SecureSessionStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A deliberately small HTTP client for the local API. Requests are always off the main
 * thread, bearer tokens are Keystore-wrapped at rest, and an expired access token is
 * refreshed once before a protected request is reported as failed.
 */
public final class ApiClient implements AutoCloseable {
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SecureSessionStore sessions;
    private final Context appContext;

    public ApiClient(Context context, SecureSessionStore sessions) {
        this.appContext = context.getApplicationContext();
        this.sessions = sessions;
    }

    public interface Callback<T> {
        void onSuccess(T value);

        void onFailure(ApiFailure failure);
    }

    public static final class ApiFailure extends Exception {
        private final int httpStatus;
        private final String code;
        private final Map<String, String> fieldErrors;

        public ApiFailure(int httpStatus, String code, String message) {
            this(httpStatus, code, message, Collections.emptyMap());
        }

        public ApiFailure(int httpStatus, String code, String message, Map<String, String> fieldErrors) {
            super(message == null || message.isBlank() ? "Không thể hoàn tất yêu cầu." : message);
            this.httpStatus = httpStatus;
            this.code = code == null ? "REQUEST_FAILED" : code;
            this.fieldErrors = Collections.unmodifiableMap(new LinkedHashMap<>(fieldErrors));
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String code() {
            return code;
        }

        public Map<String, String> fieldErrors() {
            return fieldErrors;
        }

        public boolean requiresSignIn() {
            return httpStatus == HttpURLConnection.HTTP_UNAUTHORIZED || "AUTHENTICATION_REQUIRED".equals(code);
        }
    }

    public void register(
            String email,
            String handle,
            String displayName,
            String password,
            DeviceIdentityManager.DeviceIdentity identity,
            String deviceLabel,
            Callback<Models.EmailVerificationPending> callback) {
        try {
            JSONObject device = deviceJson(identity, deviceLabel);
            JSONObject body = new JSONObject()
                    .put("email", email)
                    .put("handle", handle)
                    .put("displayName", displayName)
                    .put("password", password)
                    .put("device", device);
            json("POST", "v1/auth/register", body, false, ApiClient::parseEmailVerificationPending, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void login(
            String identifier,
            String password,
            DeviceIdentityManager.DeviceIdentity identity,
            String deviceLabel,
            Callback<Session> callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("identifier", identifier)
                    .put("password", password)
                    .put("deviceId", identity.deviceId().toString())
                    .put("device", deviceJson(identity, deviceLabel));
            json("POST", "v1/auth/login", body, false, ApiClient::parseSession, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void requestPasswordReset(String email, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/password/reset/request", new JSONObject().put("email", email), false,
                    ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void confirmEmailVerification(String email, String code, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/email-verification/confirm", new JSONObject()
                    .put("email", email)
                    .put("code", code), false, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void resendEmailVerification(String email, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/email-verification/resend", new JSONObject().put("email", email), false,
                    ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void confirmPasswordReset(String email, String code, String newPassword, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/password/reset/confirm", new JSONObject()
                    .put("email", email)
                    .put("code", code)
                    .put("newPassword", newPassword), false, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void logout(Callback<Void> callback) {
        json("POST", "v1/auth/logout", null, true, ignored -> null, callback);
    }

    public void profile(Callback<Models.Profile> callback) {
        json("GET", "v1/me", null, true, ApiClient::parseProfile, callback);
    }

    public enum ProfileField {
        DISPLAY_NAME("displayName"),
        BIO("bio"),
        BIRTH_DATE("birthDate"),
        GENDER("gender");

        private final String wireName;

        ProfileField(String wireName) {
            this.wireName = wireName;
        }
    }

    public void updateProfile(ProfileField field, String value, Callback<Models.Profile> callback) {
        try {
            JSONObject body = new JSONObject().put(field.wireName, nullableJson(value));
            json("PATCH", "v1/me", body, true, ApiClient::parseProfile, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void uploadProfileAvatar(byte[] jpeg, Callback<Void> callback) {
        binary("PUT", "v1/me/avatar", jpeg, "image/jpeg", true, null, null, ignored -> null, callback);
    }

    public void profileAvatar(Callback<byte[]> callback) {
        binary("GET", "v1/me/avatar", null, null, true, null, null, value -> value, callback);
    }

    public void removeProfileAvatar(Callback<Void> callback) {
        binary("DELETE", "v1/me/avatar", null, null, true, null, null, ignored -> null, callback);
    }

    public void activeDevices(Callback<List<Models.ActiveDevice>> callback) {
        json("GET", "v1/me/devices", null, true, ApiClient::parseActiveDevices, callback);
    }

    public void logoutOtherDevice(UUID deviceId, Callback<Void> callback) {
        json("POST", "v1/me/devices/" + deviceId + "/logout", null, true, ignored -> null, callback);
    }

    public void requestPhoneVerification(String phone, Callback<Models.PhoneVerificationRequest> callback) {
        try {
            json("POST", "v1/me/phone-verification/request", new JSONObject().put("phone", phone), true,
                    ApiClient::parsePhoneVerificationRequest, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void confirmPhoneVerification(String code, Callback<Void> callback) {
        try {
            json("POST", "v1/me/phone-verification/confirm", new JSONObject().put("code", code), true,
                    ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void localDemoPhoneCode(String phone, Callback<Models.LocalDemoSmsCode> callback) {
        json("GET", "v1/me/phone-verification/local-demo-code?phone=" + urlEncode(phone), null, true,
                ApiClient::parseLocalDemoSmsCode, callback);
    }

    public void changePassword(String currentPassword, String newPassword, Callback<Session> callback) {
        try {
            json("POST", "v1/auth/password/change", new JSONObject()
                    .put("currentPassword", currentPassword)
                    .put("newPassword", newPassword), true, ApiClient::parseSession, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void searchUsers(String query, Callback<List<Models.Profile>> callback) {
        json("GET", "v1/users/search?query=" + urlEncode(query), null, true, ApiClient::parsePublicProfiles, callback);
    }

    public void friends(Callback<List<Models.Friend>> callback) {
        json("GET", "v1/friends", null, true, ApiClient::parseFriends, callback);
    }

    public void incomingFriendRequests(Callback<List<Models.Friend>> callback) {
        json("GET", "v1/friends/requests/incoming", null, true, ApiClient::parseFriends, callback);
    }

    public void friendAction(UUID userId, String action, Callback<Void> callback) {
        String path;
        switch (action) {
            case "request" -> path = "v1/friends/requests/" + userId;
            case "accept", "reject", "cancel" -> path = "v1/friends/requests/" + userId + "/" + action;
            case "block" -> path = "v1/friends/" + userId + "/block";
            default -> {
                failImmediately(callback, new ApiFailure(0, "INVALID_FRIEND_ACTION", "Thao tác kết bạn không hợp lệ."));
                return;
            }
        }
        json("POST", path, null, true, ignored -> null, callback);
    }

    public void conversations(Callback<List<Models.Conversation>> callback) {
        json("GET", "v1/conversations", null, true, this::parseConversations, callback);
    }

    public void createConversation(
            String type, String title, Collection<UUID> memberUserIds, Callback<Models.Conversation> callback) {
        try {
            JSONArray members = new JSONArray();
            for (UUID userId : memberUserIds) {
                members.put(userId.toString());
            }
            JSONObject body = new JSONObject().put("type", type).put("memberUserIds", members);
            if (title != null) {
                body.put("title", title);
            }
            json("POST", "v1/conversations", body, true, this::parseConversation, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void addGroupMember(UUID conversationId, UUID userId, Callback<Models.Conversation> callback) {
        json("POST", "v1/conversations/" + conversationId + "/members/" + userId, null, true,
                this::parseConversation, callback);
    }

    public void removeGroupMember(UUID conversationId, UUID userId, Callback<Models.Conversation> callback) {
        json("DELETE", "v1/conversations/" + conversationId + "/members/" + userId, null, true,
                this::parseConversation, callback);
    }

    public void closeGroup(UUID conversationId, Callback<Void> callback) {
        json("DELETE", "v1/conversations/" + conversationId, null, true, ignored -> null, callback);
    }

    public void recipientDevices(UUID conversationId, Callback<List<Models.RemoteDevice>> callback) {
        json("GET", "v1/conversations/" + conversationId + "/recipient-devices", null, true,
                ApiClient::parseRemoteDevices, callback);
    }

    public void createConversationKeyEpoch(UUID conversationId, long membershipVersion, UUID epochId,
            List<MessageCrypto.KeyEnvelope> envelopes, Callback<Void> callback) {
        try {
            JSONArray wireEnvelopes = new JSONArray();
            for (MessageCrypto.KeyEnvelope envelope : envelopes) wireEnvelopes.put(keyEnvelopeJson(envelope));
            JSONObject body = new JSONObject()
                    .put("membershipVersion", membershipVersion)
                    .put("epochId", epochId.toString())
                    .put("recipientEnvelopes", wireEnvelopes);
            json("POST", "v1/conversations/" + conversationId + "/key-epochs", body, true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void conversationKeyEnvelope(UUID conversationId, long membershipVersion,
            Callback<Models.ConversationKeyEnvelope> callback) {
        json("GET", "v1/conversations/" + conversationId + "/key-epochs/" + membershipVersion + "/envelope",
                null, true, ApiClient::parseConversationKeyEnvelope, callback);
    }

    public void acknowledgeConversationKey(UUID conversationId, long membershipVersion, Callback<Void> callback) {
        json("POST", "v1/conversations/" + conversationId + "/key-epochs/" + membershipVersion + "/ack",
                null, true, ignored -> null, callback);
    }

    public void conversationKeyVersions(Callback<List<Models.ConversationKeyVersion>> callback) {
        json("GET", "v1/me/key-sync-versions", null, true, ApiClient::parseConversationKeyVersions, callback);
    }

    public void pendingDeviceSyncRequests(Callback<List<Models.PendingDeviceSync>> callback) {
        json("GET", "v1/me/devices/pending-sync", null, true, ApiClient::parsePendingDeviceSyncs, callback);
    }

    public void legacyMessageKeyPage(UUID afterId, Callback<List<Models.LegacyMessageKey>> callback) {
        String path = "v1/me/key-sync/legacy-messages" + (afterId == null ? "" : "?afterId=" + afterId);
        json("GET", path, null, true, this::parseLegacyMessageKeyPage, callback);
    }

    public void legacyAttachmentKeyPage(UUID afterId, Callback<List<Models.LegacyAttachmentKey>> callback) {
        String path = "v1/me/key-sync/legacy-attachments" + (afterId == null ? "" : "?afterId=" + afterId);
        json("GET", path, null, true, this::parseLegacyAttachmentKeyPage, callback);
    }

    public void approveDeviceSync(UUID deviceId, List<Models.ConversationKeyEnvelope> keys, Callback<Void> callback) {
        try {
            JSONArray wrappedKeys = new JSONArray();
            for (Models.ConversationKeyEnvelope key : keys) {
                wrappedKeys.put(new JSONObject()
                        .put("conversationId", key.conversationId.toString())
                        .put("membershipVersion", key.membershipVersion)
                        .put("epochId", key.epochId.toString())
                        .put("ephemeralPublicKey", key.envelope.ephemeralPublicKey())
                        .put("hkdfSalt", key.envelope.hkdfSalt())
                        .put("nonce", key.envelope.nonce())
                        .put("encryptedContentKey", key.envelope.encryptedContentKey()));
            }
            json("POST", "v1/me/devices/" + deviceId + "/approve-sync",
                    new JSONObject().put("conversationKeys", wrappedKeys), true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void saveLegacyDeviceSyncKeys(UUID deviceId,
            List<Models.WrappedLegacyKey> messageKeys,
            List<Models.WrappedLegacyKey> attachmentKeys,
            Callback<Void> callback) {
        try {
            JSONArray messages = new JSONArray();
            for (Models.WrappedLegacyKey key : messageKeys) {
                messages.put(new JSONObject()
                        .put("messageId", key.contentId.toString())
                        .put("ephemeralPublicKey", key.envelope.ephemeralPublicKey())
                        .put("hkdfSalt", key.envelope.hkdfSalt())
                        .put("nonce", key.envelope.nonce())
                        .put("encryptedContentKey", key.envelope.encryptedContentKey()));
            }
            JSONArray attachments = new JSONArray();
            for (Models.WrappedLegacyKey key : attachmentKeys) {
                attachments.put(new JSONObject()
                        .put("attachmentId", key.contentId.toString())
                        .put("ephemeralPublicKey", key.envelope.ephemeralPublicKey())
                        .put("hkdfSalt", key.envelope.hkdfSalt())
                        .put("nonce", key.envelope.nonce())
                        .put("encryptedContentKey", key.envelope.encryptedContentKey()));
            }
            JSONObject body = new JSONObject()
                    .put("messageEnvelopes", messages)
                    .put("attachmentEnvelopes", attachments);
            json("POST", "v1/me/devices/" + deviceId + "/sync-legacy-keys", body, true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void completeDeviceSync(UUID deviceId, Callback<Void> callback) {
        json("POST", "v1/me/devices/" + deviceId + "/complete-sync", null, true, ignored -> null, callback);
    }

    public void rejectDeviceSync(UUID deviceId, Callback<Void> callback) {
        json("POST", "v1/me/devices/" + deviceId + "/reject-sync", null, true, ignored -> null, callback);
    }

    public void sendMessage(
            UUID conversationId,
            MessageCrypto.EncryptedPacket packet,
            List<UUID> attachmentIds,
            Callback<Models.WireMessage> callback) {
        sendMessage(conversationId, packet, attachmentIds, null, callback);
    }

    /** Sends one account-scoped outbox item only while the same account remains signed in. */
    public void sendOutboxMessage(String accountId, UUID conversationId,
            MessageCrypto.EncryptedPacket packet, Callback<Models.WireMessage> callback) {
        sendMessage(conversationId, packet, List.of(), accountId, callback);
    }

    private void sendMessage(UUID conversationId, MessageCrypto.EncryptedPacket packet,
            List<UUID> attachmentIds, String expectedAccountId,
            Callback<Models.WireMessage> callback) {
        try {
            JSONArray envelopes = new JSONArray();
            for (MessageCrypto.KeyEnvelope envelope : packet.recipientEnvelopes()) {
                envelopes.put(new JSONObject()
                        .put("recipientDeviceId", envelope.recipientDeviceId().toString())
                        .put("ephemeralPublicKey", envelope.ephemeralPublicKey())
                        .put("hkdfSalt", envelope.hkdfSalt())
                        .put("nonce", envelope.nonce())
                        .put("encryptedContentKey", envelope.encryptedContentKey()));
            }
            JSONArray attachmentArray = new JSONArray();
            for (UUID attachmentId : attachmentIds) {
                attachmentArray.put(attachmentId.toString());
            }
            JSONObject body = new JSONObject()
                    .put("clientMessageId", packet.clientMessageId().toString())
                    .put("membershipVersion", packet.membershipVersion())
                    .put("protocolVersion", packet.protocolVersion())
                    .put("packetKind", packet.packetKind())
                    .put("nonce", packet.nonce())
                    .put("ciphertext", packet.ciphertext())
                    .put("recipientEnvelopes", envelopes)
                    .put("attachmentIds", attachmentArray);
            json("POST", "v1/conversations/" + conversationId + "/messages", body, true,
                    expectedAccountId, this::parseWireMessage, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void messagesAfter(UUID conversationId, long afterSequence, Callback<List<Models.WireMessage>> callback) {
        json("GET", "v1/conversations/" + conversationId + "/messages?after=" + Math.max(0, afterSequence), null,
                true, this::parseWireMessages, callback);
    }

    /** Loads the newest bounded message page, returned by the server in ascending sequence order. */
    public void latestMessages(UUID conversationId, int limit, Callback<List<Models.WireMessage>> callback) {
        int boundedLimit = Math.max(1, Math.min(100, limit));
        json("GET", "v1/conversations/" + conversationId + "/messages?latest=true&limit=" + boundedLimit,
                null, true, this::parseWireMessages, callback);
    }

    /** Loads one older bounded page before (exclusive) the supplied sequence, in ascending order. */
    public void messagesBefore(
            UUID conversationId,
            long beforeSequence,
            int limit,
            Callback<List<Models.WireMessage>> callback) {
        if (beforeSequence < 1) {
            failImmediately(callback, new ApiFailure(0, "INVALID_MESSAGE_CURSOR", "Con trỏ tin nhắn không hợp lệ."));
            return;
        }
        int boundedLimit = Math.max(1, Math.min(100, limit));
        json("GET", "v1/conversations/" + conversationId + "/messages?before=" + beforeSequence
                        + "&limit=" + boundedLimit,
                null, true, this::parseWireMessages, callback);
    }

    public void initiateAttachment(
            UUID conversationId,
            UUID attachmentId,
            long membershipVersion,
            long expectedSize,
            int expectedChunkCount,
            String ciphertextSha256,
            int protocolVersion,
            List<MessageCrypto.KeyEnvelope> envelopes,
            Callback<Void> callback) {
        try {
            JSONArray wireEnvelopes = new JSONArray();
            for (MessageCrypto.KeyEnvelope envelope : envelopes) {
                wireEnvelopes.put(new JSONObject()
                        .put("recipientDeviceId", envelope.recipientDeviceId().toString())
                        .put("ephemeralPublicKey", envelope.ephemeralPublicKey())
                        .put("hkdfSalt", envelope.hkdfSalt())
                        .put("nonce", envelope.nonce())
                        .put("encryptedFileKey", envelope.encryptedContentKey()));
            }
            JSONObject body = new JSONObject()
                    .put("attachmentId", attachmentId.toString())
                    .put("membershipVersion", membershipVersion)
                    .put("protocolVersion", protocolVersion)
                    .put("expectedSize", expectedSize)
                    .put("expectedChunkCount", expectedChunkCount)
                    .put("ciphertextSha256", ciphertextSha256)
                    .put("recipientEnvelopes", wireEnvelopes);
            json("POST", "v1/conversations/" + conversationId + "/attachments", body, true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void uploadAttachmentChunk(UUID attachmentId, int chunkIndex, String ciphertextSha256, byte[] ciphertext, Callback<Void> callback) {
        binary("PUT", "v1/attachments/" + attachmentId + "/chunks/" + chunkIndex, ciphertext,
                "application/octet-stream", true, "X-Chunk-Sha256", ciphertextSha256, ignored -> null, callback);
    }

    public void finalizeAttachment(UUID attachmentId, Callback<Void> callback) {
        json("POST", "v1/attachments/" + attachmentId + "/finalize", null, true, ignored -> null, callback);
    }

    public void attachmentManifest(UUID attachmentId, Callback<Models.AttachmentManifest> callback) {
        json("GET", "v1/attachments/" + attachmentId, null, true, this::parseAttachmentManifest, callback);
    }

    public void downloadAttachmentChunk(UUID attachmentId, int chunkIndex, Callback<byte[]> callback) {
        binary("GET", "v1/attachments/" + attachmentId + "/chunks/" + chunkIndex, null,
                null, true, null, null, value -> value, callback);
    }

    public Session currentSessionOrNull() {
        return sessions.readOrNull();
    }

    public void saveSession(Session session) throws Exception {
        sessions.save(session);
    }

    public void clearSession() {
        sessions.clear();
    }

    private <T> void json(
            String method,
            String path,
            JSONObject body,
            boolean authorize,
            JsonParser<T> parser,
            Callback<T> callback) {
        json(method, path, body, authorize, null, parser, callback);
    }

    private <T> void json(
            String method,
            String path,
            JSONObject body,
            boolean authorize,
            String expectedAccountId,
            JsonParser<T> parser,
            Callback<T> callback) {
        byte[] payload = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        binary(method, path, payload, payload == null ? null : "application/json; charset=utf-8", authorize, null, null,
                expectedAccountId, response -> parser.parse(asJsonObject(response)), callback);
    }

    private <T> void binary(
            String method,
            String path,
            byte[] payload,
            String contentType,
            boolean authorize,
            String headerName,
            String headerValue,
            ByteParser<T> parser,
            Callback<T> callback) {
        binary(method, path, payload, contentType, authorize, headerName, headerValue,
                null, parser, callback);
    }

    private <T> void binary(
            String method,
            String path,
            byte[] payload,
            String contentType,
            boolean authorize,
            String headerName,
            String headerValue,
            String expectedAccountId,
            ByteParser<T> parser,
            Callback<T> callback) {
        io.execute(() -> {
            try {
                if (!NetworkStatus.hasInternetNetwork(appContext)) {
                    throw new ApiFailure(0, "NO_NETWORK", "Không có kết nối mạng.");
                }
                HttpResponse response = execute(method, path, payload, contentType, authorize,
                        headerName, headerValue, expectedAccountId, true);
                if (response.status < 200 || response.status >= 300) {
                    throw failure(response);
                }
                T parsed = response.body.length == 0 ? null : parser.parse(response.body);
                main.post(() -> callback.onSuccess(parsed));
            } catch (ApiFailure failure) {
                main.post(() -> callback.onFailure(failure));
            } catch (Exception exception) {
                ApiFailure failure = new ApiFailure(0, "NETWORK_OR_PROTOCOL_ERROR", safeMessage(exception));
                main.post(() -> callback.onFailure(failure));
            }
        });
    }

    private HttpResponse execute(
            String method,
            String path,
            byte[] payload,
            String contentType,
            boolean authorize,
            String headerName,
            String headerValue,
            String expectedAccountId,
            boolean mayRefresh) throws Exception {
        Session session = authorize ? sessions.readOrNull() : null;
        if (authorize && session == null) {
            throw new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "Vui lòng đăng nhập lại.");
        }
        if (expectedAccountId != null && (session == null
                || !expectedAccountId.equals(session.userId().toString()))) {
            throw new ApiFailure(0, "ACCOUNT_SESSION_CHANGED", "Tài khoản đã thay đổi.");
        }
        HttpResponse response = executeRaw(method, path, payload, contentType, session == null ? null : session.accessToken(), headerName, headerValue);
        if (authorize && mayRefresh && response.status == HttpURLConnection.HTTP_UNAUTHORIZED && session.canRefreshAt(Instant.now())) {
            Session refreshed = refreshBlocking(session, expectedAccountId);
            if (expectedAccountId != null) {
                if (!expectedAccountId.equals(refreshed.userId().toString())
                        || !sessions.saveIfCurrent(session, refreshed)) {
                    throw new ApiFailure(0, "ACCOUNT_SESSION_CHANGED", "Tài khoản đã thay đổi.");
                }
            } else {
                sessions.save(refreshed);
            }
            response = executeRaw(method, path, payload, contentType, refreshed.accessToken(), headerName, headerValue);
        }
        return response;
    }

    private Session refreshBlocking(Session oldSession, String expectedAccountId) throws Exception {
        JSONObject body = new JSONObject().put("refreshToken", oldSession.refreshToken());
        HttpResponse response = executeRaw(
                "POST", "v1/auth/refresh", body.toString().getBytes(StandardCharsets.UTF_8),
                "application/json; charset=utf-8", null, null, null);
        if (response.status < 200 || response.status >= 300) {
            if (expectedAccountId == null) sessions.clear();
            else sessions.clearIfCurrent(oldSession);
            throw failure(response);
        }
        return parseSession(new JSONObject(new String(response.body, StandardCharsets.UTF_8)));
    }

    private HttpResponse executeRaw(
            String method,
            String path,
            byte[] payload,
            String contentType,
            String accessToken,
            String headerName,
            String headerValue) throws IOException {
        URL url = new URL(BuildConfig.API_BASE_URL + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json, application/octet-stream");
            if (accessToken != null) {
                connection.setRequestProperty("Authorization", "Bearer " + accessToken);
            }
            if (contentType != null) {
                connection.setRequestProperty("Content-Type", contentType);
            }
            if (headerName != null && headerValue != null) {
                connection.setRequestProperty(headerName, headerValue);
            }
            if (payload != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(payload.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            return new HttpResponse(status, readAtMost(stream, MAX_RESPONSE_BYTES));
        } finally {
            connection.disconnect();
        }
    }

    private Models.AttachmentManifest parseAttachmentManifest(JSONObject object) throws Exception {
        JSONObject envelope = object.isNull("recipientEnvelope") ? null : object.getJSONObject("recipientEnvelope");
        Session session = sessions.readOrNull();
        if (session == null) {
            throw new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "Vui lòng đăng nhập lại.");
        }
        return new Models.AttachmentManifest(
                UUID.fromString(object.getString("id")),
                UUID.fromString(object.getString("conversationId")),
                UUID.fromString(object.getString("uploaderDeviceId")),
                object.getLong("membershipVersion"),
                (short) object.optInt("protocolVersion", 1),
                object.getLong("expectedSize"),
                object.getInt("expectedChunkCount"),
                object.getString("ciphertextSha256"),
                envelope == null ? null : new MessageCrypto.KeyEnvelope(
                        session.deviceId(),
                        envelope.getString("ephemeralPublicKey"),
                        envelope.getString("hkdfSalt"),
                        envelope.getString("nonce"),
                        envelope.getString("encryptedFileKey")));
    }

    private static JSONObject keyEnvelopeJson(MessageCrypto.KeyEnvelope envelope) throws JSONException {
        return new JSONObject()
                .put("recipientDeviceId", envelope.recipientDeviceId().toString())
                .put("ephemeralPublicKey", envelope.ephemeralPublicKey())
                .put("hkdfSalt", envelope.hkdfSalt())
                .put("nonce", envelope.nonce())
                .put("encryptedContentKey", envelope.encryptedContentKey());
    }

    private static Models.ConversationKeyEnvelope parseConversationKeyEnvelope(JSONObject object) throws Exception {
        JSONObject envelope = object.getJSONObject("recipientEnvelope");
        return new Models.ConversationKeyEnvelope(
                UUID.fromString(object.getString("conversationId")),
                object.getLong("membershipVersion"),
                UUID.fromString(object.getString("epochId")),
                UUID.fromString(object.getString("senderDeviceId")),
                new MessageCrypto.KeyEnvelope(
                        UUID.fromString(envelope.getString("recipientDeviceId")),
                        envelope.getString("ephemeralPublicKey"),
                        envelope.getString("hkdfSalt"),
                        envelope.getString("nonce"),
                        envelope.getString("encryptedContentKey")));
    }

    private static Session parseSession(JSONObject object) throws Exception {
        return new Session(
                UUID.fromString(object.getString("userId")),
                UUID.fromString(object.getString("deviceId")),
                object.getString("accessToken"),
                Instant.parse(object.getString("accessTokenExpiresAt")),
                object.getString("refreshToken"),
                Instant.parse(object.getString("refreshTokenExpiresAt")));
    }

    private static Models.EmailVerificationPending parseEmailVerificationPending(JSONObject object) throws Exception {
        return new Models.EmailVerificationPending(
                object.getString("email"),
                Instant.parse(object.getString("expiresAt")));
    }

    private static Models.Profile parseProfile(JSONObject object) throws Exception {
        String avatarUpdatedAt = object.optString("avatarUpdatedAt", "");
        return new Models.Profile(
                UUID.fromString(object.getString("id")),
                object.getString("handle"),
                object.getString("displayName"),
                object.optString("email", ""),
                object.optBoolean("emailVerified", false),
                object.optString("phoneE164", ""),
                object.optBoolean("phoneVerified", false),
                object.optString("pendingPhoneE164", ""),
                object.optString("bio", ""),
                object.optString("birthDate", ""),
                object.optString("gender", ""),
                object.optBoolean("hasAvatar", false),
                avatarUpdatedAt.isBlank() ? null : Instant.parse(avatarUpdatedAt));
    }

    private static List<Models.Profile> parsePublicProfiles(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.Profile> profiles = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            profiles.add(new Models.Profile(
                    UUID.fromString(item.getString("id")),
                    item.getString("handle"),
                    item.getString("displayName"),
                    "", false, "", false, "", "", "", "", false, null));
        }
        return profiles;
    }

    private static List<Models.ActiveDevice> parseActiveDevices(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.ActiveDevice> devices = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            String firstLoggedInAt = item.optString("firstLoggedInAt", "");
            devices.add(new Models.ActiveDevice(
                    UUID.fromString(item.getString("deviceId")),
                    item.getString("label"),
                    item.optString("city", ""),
                    item.optString("country", ""),
                    firstLoggedInAt.isBlank() ? null : Instant.parse(firstLoggedInAt),
                    Instant.parse(item.getString("lastActiveAt")),
                    item.getInt("activeSessionCount"),
                    item.getBoolean("currentDevice")));
        }
        return devices;
    }

    private static Models.PhoneVerificationRequest parsePhoneVerificationRequest(JSONObject object) throws Exception {
        String expiresAt = object.optString("expiresAt", "");
        return new Models.PhoneVerificationRequest(
                object.getString("phoneE164"),
                expiresAt.isBlank() ? null : Instant.parse(expiresAt),
                object.optBoolean("alreadyVerified", false));
    }

    private static Models.LocalDemoSmsCode parseLocalDemoSmsCode(JSONObject object) throws Exception {
        return new Models.LocalDemoSmsCode(
                object.getString("phoneE164"),
                object.getString("code"),
                Instant.parse(object.getString("expiresAt")));
    }

    private static List<Models.Friend> parseFriends(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.Friend> friends = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            friends.add(new Models.Friend(
                    UUID.fromString(item.getString("userId")),
                    item.getString("handle"),
                    item.getString("displayName"),
                    item.getString("status"),
                    item.getBoolean("incomingRequest")));
        }
        return friends;
    }

    private List<Models.Conversation> parseConversations(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.Conversation> conversations = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            conversations.add(parseConversation(array.getJSONObject(index)));
        }
        return conversations;
    }

    private Models.Conversation parseConversation(JSONObject object) throws Exception {
        JSONArray members = object.getJSONArray("members");
        List<UUID> memberIds = new ArrayList<>(members.length());
        Map<UUID, String> memberDisplayNames = new LinkedHashMap<>();
        for (int index = 0; index < members.length(); index++) {
            JSONObject member = members.getJSONObject(index);
            UUID memberId = UUID.fromString(member.getString("userId"));
            memberIds.add(memberId);
            String displayName = member.optString("displayName", "").trim();
            if (!displayName.isEmpty()) memberDisplayNames.put(memberId, displayName);
        }
        JSONObject latestMessageObject = object.optJSONObject("latestMessage");
        Models.WireMessage latestMessage = latestMessageObject == null ? null : parseWireMessage(latestMessageObject);
        return new Models.Conversation(
                UUID.fromString(object.getString("id")),
                object.getString("type"),
                object.optString("title", ""),
                UUID.fromString(object.getString("ownerUserId")),
                object.getLong("membershipVersion"),
                object.getString("status"),
                object.optBoolean("keyReady", false),
                object.optBoolean("keySetupRequired", true),
                memberIds,
                memberDisplayNames,
                latestMessage);
    }

    private static List<Models.RemoteDevice> parseRemoteDevices(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.RemoteDevice> devices = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            devices.add(new Models.RemoteDevice(
                    UUID.fromString(item.getString("deviceId")),
                    UUID.fromString(item.getString("userId")),
                    item.getInt("keyVersion"),
                    item.getString("fingerprint"),
                    item.getString("agreementPublicKey"),
                    item.getString("signingPublicKey"),
                    item.getString("publicKeySignature")));
        }
        return devices;
    }

    private static List<Models.ConversationKeyVersion> parseConversationKeyVersions(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.ConversationKeyVersion> versions = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            versions.add(new Models.ConversationKeyVersion(
                    UUID.fromString(item.getString("conversationId")),
                    item.getLong("membershipVersion"),
                    UUID.fromString(item.getString("epochId"))));
        }
        return versions;
    }

    private static List<Models.PendingDeviceSync> parsePendingDeviceSyncs(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.PendingDeviceSync> devices = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            devices.add(new Models.PendingDeviceSync(
                    UUID.fromString(item.getString("deviceId")),
                    item.getString("label"),
                    item.getString("fingerprint"),
                    item.getString("agreementPublicKey"),
                    item.getString("signingPublicKey"),
                    item.getString("publicKeySignature")));
        }
        return devices;
    }

    private List<Models.LegacyMessageKey> parseLegacyMessageKeyPage(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        Session session = sessions.readOrNull();
        if (session == null) throw new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED,
                "AUTHENTICATION_REQUIRED", "Vui lòng đăng nhập lại.");
        List<Models.LegacyMessageKey> keys = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            JSONObject envelope = item.getJSONObject("recipientEnvelope");
            keys.add(new Models.LegacyMessageKey(
                    UUID.fromString(item.getString("messageId")),
                    UUID.fromString(item.getString("conversationId")),
                    UUID.fromString(item.getString("clientMessageId")),
                    UUID.fromString(item.getString("senderDeviceId")),
                    item.getLong("membershipVersion"),
                    item.getString("packetKind"),
                    new MessageCrypto.KeyEnvelope(session.deviceId(),
                            envelope.getString("ephemeralPublicKey"),
                            envelope.getString("hkdfSalt"), envelope.getString("nonce"),
                            envelope.getString("encryptedContentKey"))));
        }
        return keys;
    }

    private List<Models.LegacyAttachmentKey> parseLegacyAttachmentKeyPage(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        Session session = sessions.readOrNull();
        if (session == null) throw new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED,
                "AUTHENTICATION_REQUIRED", "Vui lòng đăng nhập lại.");
        List<Models.LegacyAttachmentKey> keys = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            JSONObject envelope = item.getJSONObject("recipientEnvelope");
            keys.add(new Models.LegacyAttachmentKey(
                    UUID.fromString(item.getString("attachmentId")),
                    UUID.fromString(item.getString("conversationId")),
                    UUID.fromString(item.getString("uploaderDeviceId")),
                    item.getLong("membershipVersion"),
                    new MessageCrypto.KeyEnvelope(session.deviceId(),
                            envelope.getString("ephemeralPublicKey"),
                            envelope.getString("hkdfSalt"), envelope.getString("nonce"),
                            envelope.getString("encryptedContentKey"))));
        }
        return keys;
    }

    private List<Models.WireMessage> parseWireMessages(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.WireMessage> messages = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            messages.add(parseWireMessage(array.getJSONObject(index)));
        }
        return messages;
    }

    private Models.WireMessage parseWireMessage(JSONObject object) throws Exception {
        MessageCrypto.KeyEnvelope ownEnvelope = null;
        if (!object.isNull("recipientEnvelope")) {
            JSONObject envelope = object.getJSONObject("recipientEnvelope");
            Session session = sessions.readOrNull();
            if (session == null) {
                throw new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "Vui lòng đăng nhập lại.");
            }
            // The server only returns the caller's envelope.
            ownEnvelope = new MessageCrypto.KeyEnvelope(
                    session.deviceId(),
                    envelope.getString("ephemeralPublicKey"),
                    envelope.getString("hkdfSalt"),
                    envelope.getString("nonce"),
                    envelope.getString("encryptedContentKey"));
        }
        JSONArray attachmentArray = object.optJSONArray("attachmentIds");
        List<UUID> attachmentIds = new ArrayList<>();
        if (attachmentArray != null) {
            for (int index = 0; index < attachmentArray.length(); index++) {
                attachmentIds.add(UUID.fromString(attachmentArray.getString(index)));
            }
        }
        String senderUserIdValue = object.optString("senderUserId", "");
        UUID senderUserId = senderUserIdValue.isBlank() ? null : UUID.fromString(senderUserIdValue);
        return new Models.WireMessage(
                UUID.fromString(object.getString("id")),
                UUID.fromString(object.getString("clientMessageId")),
                UUID.fromString(object.getString("senderDeviceId")),
                senderUserId,
                object.getLong("membershipVersion"),
                object.getLong("sequenceNumber"),
                (short) object.getInt("protocolVersion"),
                object.getString("packetKind"),
                object.getString("nonce"),
                object.getString("ciphertext"),
                object.getString("createdAt"),
                ownEnvelope,
                attachmentIds);
    }

    private static ApiFailure failure(HttpResponse response) {
        try {
            JSONObject error = new JSONObject(new String(response.body, StandardCharsets.UTF_8));
            Map<String, String> fieldErrors = new LinkedHashMap<>();
            JSONObject rawFieldErrors = error.optJSONObject("fieldErrors");
            if (rawFieldErrors != null) {
                for (java.util.Iterator<String> keys = rawFieldErrors.keys(); keys.hasNext();) {
                    String key = keys.next();
                    Object value = rawFieldErrors.opt(key);
                    if (value instanceof String message) fieldErrors.put(key, message);
                }
            }
            return new ApiFailure(response.status,
                    error.optString("code", "REQUEST_FAILED"),
                    error.optString("message", "Yêu cầu thất bại."), fieldErrors);
        } catch (Exception ignored) {
            return new ApiFailure(response.status, "REQUEST_FAILED", "Máy chủ từ chối yêu cầu (HTTP " + response.status + ").");
        }
    }

    private static JSONObject asJsonObject(byte[] response) throws JSONException {
        String wire = new String(response, StandardCharsets.UTF_8).trim();
        if (wire.startsWith("[")) {
            return new JSONObject().put("_array", new JSONArray(wire));
        }
        return new JSONObject(wire);
    }

    private static byte[] readAtMost(InputStream input, int maxBytes) throws IOException {
        if (input == null) {
            return new byte[0];
        }
        try (InputStream stream = input; ByteArrayOutputStream result = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (result.size() + count > maxBytes) {
                    throw new IOException("Response is larger than the allowed local limit.");
                }
                result.write(buffer, 0, count);
            }
            return result.toByteArray();
        }
    }

    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name());
        } catch (Exception impossible) {
            return "";
        }
    }

    private static JSONObject deviceJson(DeviceIdentityManager.DeviceIdentity identity, String deviceLabel) throws JSONException {
        return new JSONObject()
                .put("deviceId", identity.deviceId().toString())
                .put("label", deviceLabel)
                .put("keyVersion", identity.keyVersion())
                .put("agreementPublicKey", Base64Url.encode(identity.agreementPublicKey()))
                .put("signingPublicKey", Base64Url.encode(identity.signingPublicKey()))
                .put("publicKeySignature", Base64Url.encode(identity.publicKeySignature()))
                .put("fingerprint", identity.fingerprint());
    }

    private static Object nullableJson(String value) {
        return value == null ? JSONObject.NULL : value;
    }

    private <T> void failImmediately(Callback<T> callback, ApiFailure failure) {
        main.post(() -> callback.onFailure(failure));
    }

    private static String safeMessage(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank() ? "Không thể kết nối tới backend local." : message;
    }

    @Override
    public void close() {
        io.shutdownNow();
    }

    private interface JsonParser<T> {
        T parse(JSONObject value) throws Exception;
    }

    private interface ByteParser<T> {
        T parse(byte[] value) throws Exception;
    }

    private static final class HttpResponse {
        private final int status;
        private final byte[] body;

        private HttpResponse(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }
    }
}
