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
import java.util.Objects;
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
    private static final Object SESSION_REFRESH_LOCK = new Object();

    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SecureSessionStore sessions;
    private final Context appContext;
    private volatile String deviceSwitchToken;

    public ApiClient(Context context, SecureSessionStore sessions) {
        this.appContext = context.getApplicationContext();
        this.sessions = sessions;
    }

    public interface Callback<T> {
        void onSuccess(T value);

        void onFailure(ApiFailure failure);
    }

    public record RegistrationStarted(UUID registrationId, String email) {}
    public record RegistrationSetup(UUID userId, String setupToken) {}

    public void startRegistration(String email, String handle, String displayName, String password,
            Callback<RegistrationStarted> callback) {
        try {
            JSONObject body = new JSONObject().put("email", email).put("handle", handle)
                    .put("displayName", displayName).put("password", password);
            json("POST", "v1/auth/registration/start", body, false,
                    object -> new RegistrationStarted(UUID.fromString(object.getString("registrationId")),
                            object.getString("email")), callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void confirmRegistration(UUID registrationId, String code, Callback<RegistrationSetup> callback) {
        try {
            JSONObject body = new JSONObject().put("registrationId", registrationId.toString()).put("code", code);
            json("POST", "v1/auth/registration/confirm", body, false,
                    object -> new RegistrationSetup(UUID.fromString(object.getString("userId")),
                            object.getString("setupToken")), callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void resendRegistration(UUID registrationId, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/registration/resend",
                    new JSONObject().put("registrationId", registrationId.toString()), false, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void completeRegistrationDevice(String setupToken, DeviceIdentityManager.DeviceIdentity identity,
            String deviceLabel, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("setupToken", setupToken).put("device", deviceJson(identity, deviceLabel));
            json("POST", "v1/auth/registration/device", body, false, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public static final class LoginResult {
        private final Session session;
        private final String challengeToken;
        private final String deviceSwitchToken;

        private LoginResult(Session session, String challengeToken, String deviceSwitchToken) {
            this.session = session;
            this.challengeToken = challengeToken;
            this.deviceSwitchToken = deviceSwitchToken;
        }

        public boolean requiresTotp() {
            return challengeToken != null;
        }

        public Session session() {
            return session;
        }

        public String challengeToken() {
            return challengeToken;
        }

        public boolean requiresDeviceSwitch() {
            return deviceSwitchToken != null;
        }

        public String deviceSwitchToken() {
            return deviceSwitchToken;
        }
    }

    public static final class PeerAvatarResponse {
        public final boolean notModified;
        public final String etag;
        public final byte[] imageBytes;

        private PeerAvatarResponse(boolean notModified, String etag, byte[] imageBytes) {
            this.notModified = notModified;
            this.etag = etag;
            this.imageBytes = imageBytes;
        }
    }

    public static final class TotpSetup {
        private final String secret;
        private final String provisioningUri;

        private TotpSetup(String secret, String provisioningUri) {
            this.secret = secret;
            this.provisioningUri = provisioningUri;
        }

        public String secret() {
            return secret;
        }

        public String provisioningUri() {
            return provisioningUri;
        }
    }

    public record DeviceSwitchQrChallenge(UUID id, String method) { }
    public record DeviceSwitchQrSourceStatus(UUID requestId, boolean envelopeReady, boolean targetUnavailable) { }
    public record PasswordChangeChallenge(UUID id, String method) { }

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
            return "AUTHENTICATION_REQUIRED".equals(code) || "REFRESH_TOKEN_INVALID".equals(code)
                    || "DEVICE_SWITCHED".equals(code) || "DEVICE_SWITCH_REQUEST_EXPIRED".equals(code)
                    || "ACCOUNT_DATA_RESET".equals(code);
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
            DeviceIdentityManager.LoginProof proof,
            Callback<LoginResult> callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("identifier", identifier)
                    .put("password", password)
                    .put("deviceId", identity.deviceId().toString())
                    .put("device", deviceJson(identity, deviceLabel))
                    .put("deviceProofNonce", proof.nonce())
                    .put("deviceProofSignature", proof.signature());
            json("POST", "v1/auth/login", body, false, ApiClient::parseLoginResult, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void verifyLoginTotp(String challengeToken, String code, Callback<LoginResult> callback) {
        try {
            json("POST", "v1/auth/login/totp", new JSONObject()
                    .put("challengeToken", challengeToken)
                    .put("code", code), false, ApiClient::parseLoginResult, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void totpEnabled(Callback<Boolean> callback) {
        json("GET", "v1/auth/totp/status", null, true,
                object -> object.optBoolean("enabled", false), callback);
    }

    public void beginTotpSetup(String currentPassword, Callback<TotpSetup> callback) {
        try {
            json("POST", "v1/auth/totp/setup", new JSONObject().put("currentPassword", currentPassword), true,
                    object -> new TotpSetup(object.getString("secret"), object.getString("provisioningUri")), callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void confirmTotpSetup(String code, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/totp/setup/confirm", new JSONObject().put("code", code), true,
                    ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void cancelTotpSetup(Callback<Void> callback) {
        json("DELETE", "v1/auth/totp/setup", null, true, ignored -> null, callback);
    }

    public void disableTotp(String currentPassword, String code, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("currentPassword", currentPassword);
            if (code != null && !code.isBlank()) body.put("code", code);
            json("POST", "v1/auth/totp/disable", body, true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void checkPasswordResetEmail(String email, Callback<Boolean> callback) {
        try {
            json("POST", "v1/auth/password/reset/check", new JSONObject().put("email", email), false,
                    object -> object.getBoolean("exists"), callback);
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

    public void verifyPasswordResetCode(String email, String code, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("email", email)
                    .put("code", code);
            json("POST", "v1/auth/password/reset/verify", body, false, ignored -> null, callback);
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

    public void updatePhone(String phone, Callback<Models.Profile> callback) {
        try {
            JSONObject body = new JSONObject().put("phone", phone);
            json("PATCH", "v1/me/phone", body, true, ApiClient::parseProfile, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void registerPushToken(String token, String expectedAccountId, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("token", token);
            json("POST", "v1/me/push-token", body, true, expectedAccountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void pendingPushDeliveries(String expectedAccountId, Callback<List<Models.PushDelivery>> callback) {
        pendingPushDeliveries(expectedAccountId, null, null, callback);
    }

    public void pendingPushDeliveries(
            String expectedAccountId,
            String afterConversationId,
            Long afterSequenceNumber,
            Callback<List<Models.PushDelivery>> callback) {
        String path = "v1/me/push-deliveries/pending?limit=100";
        if (afterConversationId != null && afterSequenceNumber != null) {
            path += "&afterConversationId=" + afterConversationId + "&afterSequenceNumber=" + afterSequenceNumber;
        }
        json("GET", path, null, true, expectedAccountId, ApiClient::parsePushDeliveries, callback);
    }

    public void acknowledgePushDelivery(UUID messageId, String expectedAccountId, Callback<Void> callback) {
        json("POST", "v1/me/push-deliveries/" + messageId + "/ack", null, true,
                expectedAccountId, ignored -> null, callback);
    }

    public void failPushDelivery(UUID messageId, String code, String expectedAccountId, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("code", code);
            json("POST", "v1/me/push-deliveries/" + messageId + "/failure", body, true,
                    expectedAccountId, ignored -> null, callback);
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

    public void peerAvatar(UUID userId, String etag, String expectedAccountId,
            Callback<PeerAvatarResponse> callback) {
        peerAvatar(userId, etag, expectedAccountId, null, callback);
    }

    public void peerAvatar(UUID userId, String etag, String expectedAccountId, String searchQuery,
            Callback<PeerAvatarResponse> callback) {
        if (userId == null || expectedAccountId == null) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_INVALID", "Avatar request is invalid."));
            return;
        }
        io.execute(() -> {
            try {
                if (!NetworkStatus.hasInternetNetwork(appContext)) {
                    throw new ApiFailure(0, "NO_NETWORK", "Không có kết nối mạng.");
                }
                String path = "v1/users/" + userId + "/avatar";
                if (searchQuery != null && !searchQuery.isBlank()) {
                    path += "?query=" + urlEncode(searchQuery);
                }
                HttpResponse response = execute("GET", path, null, null,
                        true, etag == null || etag.isBlank() ? null : "If-None-Match", etag,
                        expectedAccountId, true);
                if (response.status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    main.post(() -> callback.onSuccess(new PeerAvatarResponse(true, response.etag, null)));
                    return;
                }
                if (response.status != HttpURLConnection.HTTP_OK) throw failure(response);
                if (response.body.length == 0 || response.etag == null || response.etag.isBlank()) {
                    throw new ApiFailure(response.status, "AVATAR_RESPONSE_INVALID", "Avatar response is invalid.");
                }
                main.post(() -> callback.onSuccess(new PeerAvatarResponse(false, response.etag, response.body)));
            } catch (ApiFailure failure) {
                main.post(() -> callback.onFailure(failure));
            } catch (Exception exception) {
                ApiFailure failure = new ApiFailure(0, "NETWORK_OR_PROTOCOL_ERROR", safeMessage(exception));
                main.post(() -> callback.onFailure(failure));
            }
        });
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

    public void startPasswordChange(Callback<PasswordChangeChallenge> callback) {
        json("POST", "v1/auth/password/change/start", null, true, object -> {
            String method = object.getString("method");
            if (!"EMAIL".equals(method) && !"TOTP".equals(method)) {
                throw new JSONException("Unexpected password verification method.");
            }
            return new PasswordChangeChallenge(UUID.fromString(object.getString("challengeId")), method);
        }, callback);
    }

    public void verifyPasswordChange(UUID challengeId, String code, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/password/change/verify", new JSONObject()
                    .put("challengeId", challengeId.toString()).put("code", code), true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void cancelPasswordChange(UUID challengeId, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/password/change/cancel", new JSONObject()
                    .put("challengeId", challengeId.toString()), true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void changePassword(UUID challengeId, String newPassword, Callback<Session> callback) {
        try {
            byte[] payload = new JSONObject()
                    .put("challengeId", challengeId.toString())
                    .put("newPassword", newPassword).toString().getBytes(StandardCharsets.UTF_8);
            Session initialSession = sessions.readOrNull();
            if (initialSession == null) {
                failImmediately(callback, new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED,
                        "AUTHENTICATION_REQUIRED", "Vui lòng đăng nhập lại."));
                return;
            }
            String accountId = initialSession.userId().toString();
            io.execute(() -> {
                try {
                    Session updated;
                    // A concurrent refresh must see the replacement session after the server
                    // revokes the old one, rather than clearing it before the UI saves it.
                    synchronized (SESSION_REFRESH_LOCK) {
                        if (!NetworkStatus.hasInternetNetwork(appContext)) {
                            throw new ApiFailure(0, "NO_NETWORK", "Không có kết nối mạng.");
                        }
                        Session[] usedSession = new Session[1];
                        HttpResponse response = execute("POST", "v1/auth/password/change", payload,
                                "application/json; charset=utf-8", true, null, null, accountId, true, usedSession);
                        if (response.status < 200 || response.status >= 300) throw failure(response);
                        try {
                            updated = parseSession(asJsonObject(response.body));
                            if (!sessions.saveIfCurrent(usedSession[0], updated)) throw sessionChangedFailure();
                        } catch (ApiFailure failure) {
                            throw failure;
                        } catch (Exception exception) {
                            throw new ApiFailure(0, "PASSWORD_CHANGE_SESSION_SAVE_FAILED",
                                    "Đã đổi mật khẩu. Hãy đăng nhập lại.");
                        }
                    }
                    main.post(() -> callback.onSuccess(updated));
                } catch (ApiFailure failure) {
                    main.post(() -> callback.onFailure(failure));
                } catch (Exception exception) {
                    ApiFailure failure = new ApiFailure(0, "NETWORK_OR_PROTOCOL_ERROR", safeMessage(exception));
                    main.post(() -> callback.onFailure(failure));
                }
            });
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void searchUsers(String query, Callback<List<Models.Profile>> callback) {
        json("GET", "v1/users/search?query=" + urlEncode(query), null, true, ApiClient::parsePublicProfiles, callback);
    }

    public void searchUserProfile(UUID userId, String query, Callback<Models.Profile> callback) {
        json("GET", "v1/users/" + userId + "/search-profile?query=" + urlEncode(query),
                null, true, ApiClient::parseSearchProfile, callback);
    }

    public void contactUserProfile(UUID userId, Callback<Models.Profile> callback) {
        json("GET", "v1/users/" + userId + "/contact-profile",
                null, true, ApiClient::parseSearchProfile, callback);
    }

    public void groupMemberProfile(UUID conversationId, UUID userId, Callback<Models.Profile> callback) {
        json("GET", "v1/conversations/" + conversationId + "/members/" + userId + "/profile",
                null, true, ApiClient::parseSearchProfile, callback);
    }

    public void friends(Callback<List<Models.Friend>> callback) {
        friends(null, callback);
    }

    public void friends(String expectedAccountId, Callback<List<Models.Friend>> callback) {
        json("GET", "v1/friends", null, true, expectedAccountId, ApiClient::parseFriends, callback);
    }

    public void incomingFriendRequests(Callback<List<Models.Friend>> callback) {
        json("GET", "v1/friends/requests/incoming", null, true, ApiClient::parseFriends, callback);
    }


    public void friendAction(UUID userId, String action, Callback<Void> callback) {
        friendAction(userId, action, null, callback);
    }

    public void friendAction(UUID userId, String action, String expectedAccountId, Callback<Void> callback) {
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
        json("POST", path, null, true, expectedAccountId, ignored -> null, callback);
    }

    public void removeFriend(UUID userId, String accountId, Callback<Void> callback) {
        json("DELETE", "v1/friends/" + userId, null, true, accountId, ignored -> null, callback);
    }

    public void conversations(Callback<List<Models.Conversation>> callback) {
        json("GET", "v1/conversations?includeCalls=true", null, true, this::parseConversations, callback);
    }

    public void conversations(String expectedAccountId, Callback<List<Models.Conversation>> callback) {
        json("GET", "v1/conversations?includeCalls=true", null, true, expectedAccountId, this::parseConversations, callback);
    }

    public void createConversation(
            String type, String title, Collection<UUID> memberUserIds, Callback<Models.Conversation> callback) {
        createConversation(type, title, memberUserIds, null, callback);
    }

    public void createConversation(
            String type, String title, Collection<UUID> memberUserIds, String groupAvatarId,
            Callback<Models.Conversation> callback) {
        createConversation(type, title, memberUserIds, groupAvatarId, null, callback);
    }

    public void createConversation(
            String type, String title, Collection<UUID> memberUserIds, String groupAvatarId,
            String expectedAccountId, Callback<Models.Conversation> callback) {
        try {
            JSONArray members = new JSONArray();
            for (UUID userId : memberUserIds) {
                members.put(userId.toString());
            }
            JSONObject body = new JSONObject().put("type", type).put("memberUserIds", members);
            if (title != null) {
                body.put("title", title);
            }
            if (groupAvatarId != null) {
                body.put("groupAvatarId", groupAvatarId);
            }
            json("POST", "v1/conversations", body, true, expectedAccountId, this::parseConversation, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void closeGroup(UUID conversationId, Callback<Void> callback) {
        json("DELETE", "v1/conversations/" + conversationId, null, true, ignored -> null, callback);
    }

    public void leaveGroup(UUID conversationId, String accountId, Callback<Void> callback) {
        json("POST", "v1/conversations/" + conversationId + "/leave", null, true,
                accountId, ignored -> null, callback);
    }

    public void updateConversationSettings(UUID conversationId, String accountId,
            Boolean muted, Long clearThroughSequence, Callback<Models.ConversationSettings> callback) {
        updateConversationSettings(conversationId, accountId, muted, clearThroughSequence, null, callback);
    }

    public void markConversationRead(UUID conversationId, String accountId, long readThroughSequence,
            Callback<Models.ConversationSettings> callback) {
        updateConversationSettings(conversationId, accountId, null, null, readThroughSequence, callback);
    }

    private void updateConversationSettings(UUID conversationId, String accountId, Boolean muted,
            Long clearThroughSequence, Long readThroughSequence, Callback<Models.ConversationSettings> callback) {
        try {
            JSONObject body = new JSONObject();
            if (muted != null) body.put("notificationsMuted", muted.booleanValue());
            if (clearThroughSequence != null) body.put("clearThroughSequence", clearThroughSequence.longValue());
            if (readThroughSequence != null) body.put("readThroughSequence", readThroughSequence.longValue());
            json("PUT", "v1/conversations/" + conversationId + "/settings", body, true, accountId,
                    ApiClient::parseConversationSettings, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public record GroupAddition(UUID operationId, UUID keyId, boolean completed, List<Models.RemoteDevice> devices) {}

    public void prepareGroupAddition(UUID conversationId, UUID operationId, Collection<UUID> members,
            String accountId, Callback<GroupAddition> callback) {
        try {
            JSONArray selected = new JSONArray();
            for (UUID member : members) selected.put(member.toString());
            JSONObject body = new JSONObject().put("operationId", operationId.toString()).put("memberUserIds", selected);
            json("POST", "v1/conversations/" + conversationId + "/member-additions", body, true, accountId, object -> {
                JSONArray array = object.getJSONArray("devices");
                List<Models.RemoteDevice> devices = new ArrayList<>();
                for (int i = 0; i < array.length(); i++) devices.add(parseRemoteDevice(array.getJSONObject(i)));
                return new GroupAddition(UUID.fromString(object.getString("operationId")),
                        UUID.fromString(object.getString("keyId")), object.getBoolean("completed"), devices);
            }, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void commitGroupAddition(UUID conversationId, UUID operationId, UUID keyId,
            List<MessageCrypto.KeyEnvelope> envelopes, String accountId, Callback<Void> callback) {
        try {
            JSONObject body = groupKeyBody(keyId, envelopes);
            json("POST", "v1/conversations/" + conversationId + "/member-additions/" + operationId + "/commit",
                    body, true, accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    private static JSONObject groupKeyBody(UUID keyId, List<MessageCrypto.KeyEnvelope> envelopes) throws JSONException {
        JSONArray array = new JSONArray();
        for (MessageCrypto.KeyEnvelope envelope : envelopes) array.put(keyEnvelopeJson(envelope));
        return new JSONObject().put("keyId", keyId.toString()).put("recipientEnvelopes", array);
    }

    public void recipientDevices(UUID conversationId, Callback<List<Models.RemoteDevice>> callback) {
        json("GET", "v1/conversations/" + conversationId + "/recipient-devices", null, true,
                ApiClient::parseRemoteDevices, callback);
    }

    public void createGroupKey(UUID conversationId, UUID keyId,
            List<MessageCrypto.KeyEnvelope> envelopes, String accountId, Callback<Void> callback) {
        try {
            JSONObject body = groupKeyBody(keyId, envelopes);
            json("POST", "v1/conversations/" + conversationId + "/group-key", body, true, accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void chatKeyState(UUID conversationId, String accountId, Callback<Models.ChatWriteState> callback) {
        json("GET", "v1/conversations/" + conversationId + "/keys/current", null, true, accountId, object ->
                new Models.ChatWriteState(object.isNull("keyId") ? null : UUID.fromString(object.getString("keyId")),
                        object.getString("type")), callback);
    }

    public void ensureDirectKey(UUID conversationId, String accountId, Callback<Models.ChatKeyContext> callback) {
        json("POST", "v1/conversations/" + conversationId + "/direct-key", null, true, accountId,
                ApiClient::parseChatKeyContext, callback);
    }

    public void chatKeyContext(UUID conversationId, UUID keyId, String accountId, Callback<Models.ChatKeyContext> callback) {
        json("GET", "v1/conversations/" + conversationId + "/keys/" + keyId, null, true, accountId,
                ApiClient::parseChatKeyContext, callback);
    }

    public void acknowledgeConversationKey(UUID conversationId, UUID keyId, Callback<Void> callback) {
        json("POST", "v1/conversations/" + conversationId + "/keys/" + keyId + "/ack", null, true,
                ignored -> null, callback);
    }

    public void reserveChatNonces(UUID conversationId, UUID keyId, UUID messageId,
            UUID attachmentId, List<String> nonces, String accountId, Callback<UUID> callback) {
        reserveChatNonces(conversationId, keyId, messageId, attachmentId, null, nonces, accountId, callback);
    }

    public void reserveChatNonces(UUID conversationId, UUID keyId, UUID messageId,
            UUID attachmentId, UUID targetMessageId, List<String> nonces, String accountId, Callback<UUID> callback) {
        reserveChatNonces(conversationId, keyId, messageId, attachmentId, targetMessageId, false, nonces, accountId, callback);
    }

    public void reserveChatNonces(UUID conversationId, UUID keyId, UUID messageId,
            UUID attachmentId, UUID targetMessageId, boolean chunkedAttachment, List<String> nonces,
            String accountId, Callback<UUID> callback) {
        try {
            JSONObject body = new JSONObject().put("keyId", keyId.toString())
                    .put("clientMessageId", messageId.toString())
                    .put("nonces", new JSONArray(nonces));
            if (attachmentId != null) body.put("attachmentId", attachmentId.toString());
            if (targetMessageId != null) body.put("reactionMessageId", targetMessageId.toString());
            if (chunkedAttachment) body.put("chunkedAttachment", true);
            json("POST", "v1/conversations/" + conversationId + "/nonces", body, true, accountId,
                    object -> UUID.fromString(object.getString("reservationId")), callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void appendAttachmentNonces(UUID conversationId, UUID keyId, UUID messageId, UUID attachmentId,
            UUID reservationId, int firstChunkIndex, List<String> nonces, String accountId, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("keyId", keyId.toString())
                    .put("clientMessageId", messageId.toString()).put("attachmentId", attachmentId.toString())
                    .put("reservationId", reservationId.toString()).put("firstChunkIndex", firstChunkIndex)
                    .put("nonces", new JSONArray(nonces));
            json("POST", "v1/conversations/" + conversationId + "/attachment-chunk-nonces", body, true,
                    accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void groupKeysForDeviceSync(Callback<List<Models.GroupKeyForSync>> callback) {
        json("GET", "v1/me/device-sync/group-keys", null, true, ApiClient::parseGroupKeysForDeviceSync, callback);
    }

    public void pendingDeviceSyncRequests(Callback<List<Models.PendingDeviceSync>> callback) {
        json("GET", "v1/me/devices/pending-sync", null, true, ApiClient::parsePendingDeviceSyncs, callback);
    }

    public void approveDeviceSync(UUID deviceId, List<Models.GroupKeyTransfer> keys, Callback<Void> callback) {
        try {
            JSONArray wrappedKeys = new JSONArray();
            for (Models.GroupKeyTransfer key : keys) {
                wrappedKeys.put(new JSONObject()
                        .put("conversationId", key.conversationId().toString())

                        .put("keyId", key.keyId().toString())
                        .put("hkdfSalt", key.envelope().hkdfSalt())
                        .put("nonce", key.envelope().nonce())
                        .put("encryptedContentKey", key.envelope().encryptedContentKey()));
            }
            json("POST", "v1/me/devices/" + deviceId + "/approve-sync",
                    new JSONObject().put("conversationKeys", wrappedKeys), true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void completeDeviceSync(UUID deviceId, Callback<Void> callback) {
        json("POST", "v1/me/devices/" + deviceId + "/complete-sync", null, true, ignored -> null, callback);
    }

    public void deviceSwitchStatus(Callback<Models.DeviceSwitchStatus> callback) {
        json("GET", "v1/auth/device-switch/status", null, true, ApiClient::parseDeviceSwitchStatus, callback);
    }

    public void startDeviceSwitchQr(Callback<DeviceSwitchQrChallenge> callback) {
        json("POST", "v1/auth/device-switch/qr/start", null, true,
                object -> new DeviceSwitchQrChallenge(UUID.fromString(object.getString("challengeId")),
                        object.getString("method")), callback);
    }

    public void verifyDeviceSwitchQr(UUID challengeId, String code, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/device-switch/qr/verify",
                    new JSONObject().put("challengeId", challengeId.toString()).put("code", code),
                    true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void registerDeviceSwitchQr(UUID challengeId, String token, Callback<Instant> callback) {
        try {
            json("POST", "v1/auth/device-switch/qr/register",
                    new JSONObject().put("challengeId", challengeId.toString()).put("token", token),
                    true, object -> Instant.parse(object.getString("expiresAt")), callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void sourceDeviceSwitchQrStatus(UUID challengeId, Callback<DeviceSwitchQrSourceStatus> callback) {
        try {
            json("POST", "v1/auth/device-switch/qr/status", new JSONObject().put("challengeId", challengeId.toString()),
                    true, object -> new DeviceSwitchQrSourceStatus(object.isNull("requestId") ? null
                            : UUID.fromString(object.getString("requestId")), object.optBoolean("envelopeReady"),
                            object.optBoolean("targetUnavailable")), callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void submitDeviceSwitchQrEnvelope(UUID challengeId, String envelope, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/device-switch/qr/envelope",
                    new JSONObject().put("challengeId", challengeId.toString()).put("envelope", envelope),
                    true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void claimDeviceSwitchQr(String token, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/device-switch/qr/claim", new JSONObject().put("token", token),
                    true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void receiveDeviceSwitchQrEnvelope(Callback<String> callback) {
        json("GET", "v1/auth/device-switch/qr/envelope", null, true,
                object -> object.isNull("envelope") ? null : object.getString("envelope"), callback);
    }

    public void cancelDeviceSwitchQr(UUID challengeId, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/device-switch/qr/cancel", new JSONObject().put("challengeId", challengeId.toString()),
                    true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void accountEcdhKeyStatus(String accountId, Callback<Boolean> callback) {
        json("GET", "v1/auth/account-ecdh-key", null, true, accountId, object -> object.getBoolean("registered"), callback);
    }

    public void registerAccountEcdhKey(String accountId, int keyVersion, String publicKey, String deviceSignature,
            Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("keyVersion", keyVersion)
                    .put("publicKey", publicKey)
                    .put("deviceSignature", deviceSignature);
            json("POST", "v1/auth/account-ecdh-key", body, true, accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void reauthenticateDeviceSwitch(UUID targetDeviceId, String currentPassword,
            Callback<UUID> callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("targetDeviceId", targetDeviceId.toString())
                    .put("currentPassword", currentPassword);
            json("POST", "v1/auth/device-switch/reauth", body, true,
                    object -> UUID.fromString(object.getString("requestId")), callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void confirmDeviceSwitchAccountKey(String signature, Callback<Void> callback) {
        try {
            json("POST", "v1/auth/device-switch/account-key-proof",
                    new JSONObject().put("signature", signature), true, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void deviceSwitchManifest(Callback<Models.DeviceSwitchManifest> callback) {
        json("GET", "v1/auth/device-switch/manifest", null, true, ApiClient::parseDeviceSwitchManifest, callback);
    }

    public void cancelDeviceSwitch(Callback<Void> callback) {
        json("POST", "v1/auth/device-switch/cancel", null, true, ignored -> null, callback);
    }

    public void completeDeviceSwitch(List<Models.DownloadedConversationHistory> histories,
            Callback<Session> callback) {
        try {
            JSONArray values = new JSONArray();
            for (Models.DownloadedConversationHistory item : histories) {
                values.put(new JSONObject()
                        .put("conversationId", item.conversationId.toString())
                        .put("downloadedMessageCount", item.downloadedMessageCount)
                        .put("lastSequence", item.lastSequence)
                        .put("historyComplete", item.historyComplete));
            }
            json("POST", "v1/auth/device-switch/complete", new JSONObject().put("history", values), true,
                    ApiClient::parseSession, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void setDeviceSwitchToken(String token) {
        deviceSwitchToken = token == null || token.isBlank() ? null : token;
    }

    public void clearDeviceSwitchToken() {
        deviceSwitchToken = null;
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

    public void sendOutboxMessage(String accountId, UUID conversationId,
            MessageCrypto.EncryptedPacket packet, List<UUID> attachmentIds, Callback<Models.WireMessage> callback) {
        sendMessage(conversationId, packet, attachmentIds, accountId, callback);
    }

    private void sendMessage(UUID conversationId, MessageCrypto.EncryptedPacket packet,
            List<UUID> attachmentIds, String expectedAccountId,
            Callback<Models.WireMessage> callback) {
        try {
            JSONArray attachmentArray = new JSONArray();
            for (UUID attachmentId : attachmentIds) {
                attachmentArray.put(attachmentId.toString());
            }
            JSONObject body = new JSONObject()
                    .put("clientMessageId", packet.clientMessageId().toString())

                    .put("keyId", packet.keyId().toString())
                    .put("packetKind", packet.packetKind())
                    .put("nonce", packet.nonce())
                    .put("ciphertext", packet.ciphertext())
                    .put("attachmentIds", attachmentArray);
            if (packet.contextNonce() != null) {
                body.put("contextNonce", packet.contextNonce()).put("contextCiphertext", packet.contextCiphertext());
            }
            json("POST", "v1/conversations/" + conversationId + "/messages", body, true,
                    expectedAccountId, this::parseWireMessage, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void appendMessageReaction(UUID conversationId, UUID messageId, UUID clientMessageId, UUID keyId,
            String nonce, String ciphertext, String accountId, Callback<Models.MessageReaction> callback) {
        try {
            JSONObject body = new JSONObject().put("clientMessageId", clientMessageId.toString())
                    .put("keyId", keyId.toString()).put("nonce", nonce).put("ciphertext", ciphertext);
            json("POST", "v1/conversations/" + conversationId + "/messages/" + messageId + "/reaction-events",
                    body, true, accountId, ApiClient::parseMessageReaction, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void messageReactions(UUID conversationId, List<UUID> messageIds, String accountId,
            Callback<List<Models.MessageReaction>> callback) {
        try {
            JSONArray ids = new JSONArray();
            for (UUID id : messageIds) ids.put(id.toString());
            JSONObject body = new JSONObject().put("messageIds", ids);
            json("POST", "v1/conversations/" + conversationId + "/reactions/query", body, true, accountId, object -> {
                JSONArray packets = object.getJSONArray("_array");
                List<Models.MessageReaction> result = new ArrayList<>(packets.length());
                for (int i = 0; i < packets.length(); i++) result.add(parseMessageReaction(packets.getJSONObject(i)));
                return result;
            }, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void messageReactionEvents(UUID conversationId, List<UUID> messageIds, long after, String accountId,
            Callback<Models.MessageReactionPage> callback) {
        try {
            JSONArray ids = new JSONArray();
            for (UUID id : messageIds) ids.put(id.toString());
            JSONObject body = new JSONObject().put("messageIds", ids).put("after", after);
            json("POST", "v1/conversations/" + conversationId + "/reaction-events/query", body, true, accountId, object -> {
                JSONArray packets = object.getJSONArray("reactions");
                List<Models.MessageReaction> result = new ArrayList<>(packets.length());
                for (int i = 0; i < packets.length(); i++) result.add(parseMessageReaction(packets.getJSONObject(i)));
                return new Models.MessageReactionPage(result, object.optLong("nextAfter", 0));
            }, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    private static Models.MessageReaction parseMessageReaction(JSONObject object) throws JSONException {
        return new Models.MessageReaction(UUID.fromString(object.getString("messageId")),
                UUID.fromString(object.getString("userId")), UUID.fromString(object.getString("senderDeviceId")),
                UUID.fromString(object.getString("clientMessageId")), UUID.fromString(object.getString("keyId")),
                object.getString("nonce"), object.getString("ciphertext"), object.getLong("revision"),
                object.optBoolean("additive"));
    }

    public void recallMessage(UUID conversationId, UUID messageId, String accountId, Callback<Models.MessageRecall> callback) {
        json("POST", "v1/conversations/" + conversationId + "/messages/" + messageId + "/recall",
                null, true, accountId, ApiClient::parseMessageRecall, callback);
    }

    public void messageRecallsAfter(UUID conversationId, long after, String accountId,
            Callback<List<Models.MessageRecall>> callback) {
        json("GET", "v1/conversations/" + conversationId + "/recalls?after=" + after,
                null, true, accountId, object -> {
                    JSONArray items = object.getJSONArray("_array");
                    List<Models.MessageRecall> result = new ArrayList<>(items.length());
                    for (int i = 0; i < items.length(); i++) result.add(parseMessageRecall(items.getJSONObject(i)));
                    return result;
                }, callback);
    }

    private static Models.MessageRecall parseMessageRecall(JSONObject object) throws JSONException {
        return new Models.MessageRecall(UUID.fromString(object.getString("messageId")),
                object.getString("recalledAt"), object.getLong("sequence"));
    }

    public void callIceConfiguration(String accountId, Callback<List<Models.CallIceServer>> callback) {
        json("GET", "v1/calls/ice", null, true, accountId, object -> {
            JSONArray ice = object.getJSONArray("iceServers");
            List<Models.CallIceServer> servers = new ArrayList<>(ice.length());
            for (int i = 0; i < ice.length(); i++) {
                JSONObject item = ice.getJSONObject(i);
                JSONArray urls = item.getJSONArray("urls");
                List<String> addresses = new ArrayList<>(urls.length());
                for (int j = 0; j < urls.length(); j++) addresses.add(urls.getString(j));
                servers.add(new Models.CallIceServer(addresses, item.optString("username", ""),
                        item.optString("credential", "")));
            }
            return servers;
        }, callback);
    }

    public void incomingDirectCall(String accountId, Callback<Models.DirectCall> callback) {
        json("GET", "v1/calls/incoming", null, true, accountId, object -> {
            JSONObject call = object.optJSONObject("call");
            return call == null ? null : parseDirectCall(call);
        }, callback);
    }

    public void startDirectCall(UUID id, UUID conversationId, UUID keyId, Models.CallMedia kind, String offer,
            String accountId, Callback<Models.DirectCall> callback) {
        try {
            JSONObject body = new JSONObject().put("callId", id.toString()).put("conversationId", conversationId.toString())
                    .put("keyId", keyId.toString()).put("mediaKind", kind.name()).put("offer", offer);
            json("POST", "v1/calls", body, true, accountId, ApiClient::parseDirectCall, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", "Không thể tạo cuộc gọi."));
        }
    }

    public void answerDirectCall(UUID id, String answer, String accountId, Callback<Models.DirectCall> callback) {
        try {
            json("POST", "v1/calls/" + id + "/answer", new JSONObject().put("answer", answer), true, accountId,
                    ApiClient::parseDirectCall, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", "Không thể trả lời cuộc gọi."));
        }
    }

    public void cancelDirectCallBeforeRinging(UUID id, UUID conversationId, Models.CallMedia media,
            String accountId, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("callId", id.toString())
                    .put("conversationId", conversationId.toString()).put("mediaKind", media.name());
            json("POST", "v1/calls/cancel", body, true, accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", "Không thể lưu lịch sử cuộc gọi."));
        }
    }

    public void refreshDirectCall(UUID id, String accountId, boolean connected, Callback<Models.DirectCall> callback) {
        try {
            JSONObject body = connected ? new JSONObject().put("connected", true) : null;
            json("POST", "v1/calls/" + id + "/refresh", body, true, accountId, ApiClient::parseDirectCall, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", "Không thể cập nhật cuộc gọi."));
        }
    }

    public void endDirectCall(UUID id, String accountId, boolean connected, boolean failed, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("connected", connected).put("failed", failed);
            json("POST", "v1/calls/" + id + "/end", body, true, accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", "Không thể kết thúc cuộc gọi."));
        }
    }

    public void declineRingingCall(UUID id, String accountId, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("declineRingingOnly", true);
            json("POST", "v1/calls/" + id + "/end", body, true, accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", "Không thể từ chối cuộc gọi."));
        }
    }

    private static Models.DirectCall parseDirectCall(JSONObject object) throws JSONException {
        return new Models.DirectCall(UUID.fromString(object.getString("id")), UUID.fromString(object.getString("conversationId")),
                UUID.fromString(object.getString("keyId")), UUID.fromString(object.getString("callerUserId")),
                UUID.fromString(object.getString("calleeUserId")), UUID.fromString(object.getString("callerDeviceId")),
                UUID.fromString(object.getString("calleeDeviceId")), object.optString("callerName", "Người dùng"),
                Models.CallMedia.valueOf(object.getString("mediaKind")), Models.CallState.valueOf(object.getString("state")),
                object.optString("offer", null), object.optString("answer", null),
                "RECIPIENT_BUSY".equals(object.optString("endReason")), object.optLong("expiresAtEpochMillis"));
    }

    public void messagesAfter(UUID conversationId, long afterSequence, Callback<List<Models.WireMessage>> callback) {
        json("GET", "v1/conversations/" + conversationId + "/messages?includeCalls=true&after=" + Math.max(0, afterSequence), null,
                true, this::parseWireMessages, callback);
    }

    public void messagesAfter(
            UUID conversationId,
            long afterSequence,
            String expectedAccountId,
            Callback<List<Models.WireMessage>> callback) {
        json("GET", "v1/conversations/" + conversationId + "/messages?after=" + Math.max(0, afterSequence), null,
                true, expectedAccountId, this::parseWireMessages, callback);
    }

    /** Loads the newest bounded message page, returned by the server in ascending sequence order. */
    public void latestMessages(UUID conversationId, int limit, Callback<List<Models.WireMessage>> callback) {
        latestMessages(conversationId, limit, true, callback);
    }

    public void latestEncryptedMessages(UUID conversationId, int limit, Callback<List<Models.WireMessage>> callback) {
        latestMessages(conversationId, limit, false, callback);
    }

    private void latestMessages(UUID conversationId, int limit, boolean includeCalls,
            Callback<List<Models.WireMessage>> callback) {
        int boundedLimit = Math.max(1, Math.min(100, limit));
        json("GET", "v1/conversations/" + conversationId + "/messages?latest=true&limit=" + boundedLimit
                        + (includeCalls ? "&includeCalls=true" : ""),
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
                        + "&limit=" + boundedLimit + "&includeCalls=true",
                null, true, this::parseWireMessages, callback);
    }

    public void initiateAttachment(UUID conversationId, UUID attachmentId, UUID keyId,

            UUID clientMessageId, UUID reservationId, long expectedSize,
            int expectedChunkCount, String ciphertextSha256, String accountId, Callback<Void> callback) {
        try {
            JSONObject body = new JSONObject().put("attachmentId", attachmentId.toString())
                    .put("keyId", keyId.toString())
                    .put("clientMessageId", clientMessageId.toString()).put("reservationId", reservationId.toString())
                    .put("expectedSize", expectedSize).put("expectedChunkCount", expectedChunkCount)
                    .put("ciphertextSha256", ciphertextSha256);
            json("POST", "v1/conversations/" + conversationId + "/attachments", body, true,
                    accountId, ignored -> null, callback);
        } catch (JSONException exception) {
            failImmediately(callback, new ApiFailure(0, "REQUEST_ENCODING_FAILED", exception.getMessage()));
        }
    }

    public void uploadAttachmentChunk(UUID attachmentId, int chunkIndex, String ciphertextSha256, byte[] ciphertext, Callback<Void> callback) {
        uploadAttachmentChunk(attachmentId, chunkIndex, ciphertextSha256, ciphertext, null, callback);
    }

    public void uploadAttachmentChunk(UUID attachmentId, int chunkIndex, String ciphertextSha256, byte[] ciphertext,
            String expectedAccountId, Callback<Void> callback) {
        binary("PUT", "v1/attachments/" + attachmentId + "/chunks/" + chunkIndex, ciphertext,
                "application/octet-stream", true, "X-Chunk-Sha256", ciphertextSha256, expectedAccountId, ignored -> null, callback);
    }

    public void finalizeAttachment(UUID attachmentId, Callback<Void> callback) {
        finalizeAttachment(attachmentId, null, callback);
    }

    public void finalizeAttachment(UUID attachmentId, String expectedAccountId, Callback<Void> callback) {
        json("POST", "v1/attachments/" + attachmentId + "/finalize", null, true, expectedAccountId, ignored -> null, callback);
    }

    public void abortAttachment(UUID attachmentId, String accountId, Callback<Void> callback) {
        json("DELETE", "v1/attachments/" + attachmentId + "/upload", null, true, accountId, ignored -> null, callback);
    }

    public void attachmentManifest(UUID attachmentId, Callback<Models.AttachmentManifest> callback) {
        attachmentManifest(attachmentId, null, callback);
    }

    public void attachmentManifest(UUID attachmentId, String expectedAccountId, Callback<Models.AttachmentManifest> callback) {
        json("GET", "v1/attachments/" + attachmentId, null, true, expectedAccountId, this::parseAttachmentManifest, callback);
    }

    public void downloadAttachmentChunk(UUID attachmentId, int chunkIndex, String accountId, Callback<byte[]> callback) {
        binary("GET", "v1/attachments/" + attachmentId + "/chunks/" + chunkIndex, null,
                null, true, null, accountId, value -> value, callback);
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
        return execute(method, path, payload, contentType, authorize, headerName, headerValue,
                expectedAccountId, mayRefresh, null);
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
            boolean mayRefresh,
            Session[] usedSession) throws Exception {
        Session session = authorize ? sessions.readOrNull() : null;
        if (authorize && session == null) {
            if (deviceSwitchToken == null) {
                throw new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "Vui lòng đăng nhập lại.");
            }
        }
        if (expectedAccountId != null && (session == null
                || !expectedAccountId.equals(session.userId().toString()))) {
            throw new ApiFailure(0, "ACCOUNT_SESSION_CHANGED", "Tài khoản đã thay đổi.");
        }
        String bearerToken = deviceSwitchToken != null ? deviceSwitchToken : session == null ? null : session.accessToken();
        if (usedSession != null) usedSession[0] = session;
        HttpResponse response = executeRaw(method, path, payload, contentType, bearerToken, headerName, headerValue);
        if (authorize && deviceSwitchToken == null && mayRefresh && response.status == HttpURLConnection.HTTP_UNAUTHORIZED
                && session != null && session.canRefreshAt(Instant.now())
                && "AUTHENTICATION_REQUIRED".equals(failure(response).code())) {
            Session refreshed = refreshSessionBlocking(session, expectedAccountId);
            if (usedSession != null) usedSession[0] = refreshed;
            response = executeRaw(method, path, payload, contentType, refreshed.accessToken(), headerName, headerValue);
        }
        return response;
    }

    private Session refreshSessionBlocking(Session sessionUsedForRequest, String expectedAccountId) throws Exception {
        synchronized (SESSION_REFRESH_LOCK) {
            Session current = sessions.readOrNull();
            if (!sameSessionOwner(sessionUsedForRequest, current)
                    || (expectedAccountId != null && !expectedAccountId.equals(current.userId().toString()))) {
                throw sessionChangedFailure();
            }

            // Another ApiClient may already have rotated this session while this request waited.
            if (!sameRefreshToken(sessionUsedForRequest, current)) return current;
            if (!current.canRefreshAt(Instant.now())) {
                sessions.clearIfCurrent(current);
                throw new ApiFailure(HttpURLConnection.HTTP_UNAUTHORIZED, "REFRESH_TOKEN_INVALID", "Vui lòng đăng nhập lại.");
            }

            Session refreshed;
            try {
                refreshed = refreshBlocking(current);
            } catch (ApiFailure failure) {
                Session latest = sessions.readOrNull();
                if (sameSessionOwner(current, latest) && !sameRefreshToken(current, latest)) {
                    if (expectedAccountId != null && !expectedAccountId.equals(latest.userId().toString())) {
                        throw sessionChangedFailure();
                    }
                    return latest;
                }
                if (isTerminalRefreshFailure(failure)) sessions.clearIfCurrent(current);
                throw failure;
            }

            if (expectedAccountId != null && !expectedAccountId.equals(refreshed.userId().toString())) {
                throw sessionChangedFailure();
            }
            if (sessions.saveIfCurrent(current, refreshed)) return refreshed;

            Session latest = sessions.readOrNull();
            if (sameSessionOwner(current, latest) && !sameRefreshToken(current, latest)) {
                if (expectedAccountId != null && !expectedAccountId.equals(latest.userId().toString())) {
                    throw sessionChangedFailure();
                }
                return latest;
            }
            throw sessionChangedFailure();
        }
    }

    private Session refreshBlocking(Session oldSession) throws Exception {
        JSONObject body = new JSONObject().put("refreshToken", oldSession.refreshToken());
        HttpResponse response = executeRaw(
                "POST", "v1/auth/refresh", body.toString().getBytes(StandardCharsets.UTF_8),
                "application/json; charset=utf-8", null, null, null);
        if (response.status < 200 || response.status >= 300) {
            throw failure(response);
        }
        return parseSession(new JSONObject(new String(response.body, StandardCharsets.UTF_8)));
    }

    private static boolean sameSessionOwner(Session first, Session second) {
        return first != null && second != null
                && first.userId().equals(second.userId())
                && first.deviceId().equals(second.deviceId());
    }

    private static boolean sameRefreshToken(Session first, Session second) {
        return first != null && second != null && Objects.equals(first.refreshToken(), second.refreshToken());
    }

    private static boolean isTerminalRefreshFailure(ApiFailure failure) {
        return "REFRESH_TOKEN_INVALID".equals(failure.code())
                || "DEVICE_SWITCHED".equals(failure.code())
                || "ACCOUNT_DATA_RESET".equals(failure.code());
    }

    private static ApiFailure sessionChangedFailure() {
        return new ApiFailure(0, "ACCOUNT_SESSION_CHANGED", "Tài khoản đã thay đổi.");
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
            InputStream stream = status >= 400 ? connection.getErrorStream()
                    : status == HttpURLConnection.HTTP_NOT_MODIFIED ? null : connection.getInputStream();
            return new HttpResponse(status, readAtMost(stream, MAX_RESPONSE_BYTES), connection.getHeaderField("ETag"));
        } finally {
            connection.disconnect();
        }
    }

    private Models.AttachmentManifest parseAttachmentManifest(JSONObject object) throws Exception {
        return new Models.AttachmentManifest(
                UUID.fromString(object.getString("id")), UUID.fromString(object.getString("conversationId")),
                UUID.fromString(object.getString("uploaderDeviceId")),
                UUID.fromString(object.getString("keyId")), object.getLong("expectedSize"),
                object.getInt("expectedChunkCount"), object.getString("ciphertextSha256"));
    }

    private static JSONObject keyEnvelopeJson(MessageCrypto.KeyEnvelope envelope) throws JSONException {
        return new JSONObject().put("recipientDeviceId", envelope.recipientDeviceId().toString())
                .put("hkdfSalt", envelope.hkdfSalt()).put("nonce", envelope.nonce())
                .put("encryptedContentKey", envelope.encryptedContentKey());
    }

    public static Models.ChatKeyContext parseChatKeyContext(JSONObject object) throws Exception {
        String type = object.getString("type");
        UUID conversationId = UUID.fromString(object.getString("conversationId"));
        UUID keyId = UUID.fromString(object.getString("keyId"));

        if ("DIRECT".equals(type)) {
            JSONArray accounts = object.getJSONArray("accounts");
            if (accounts.length() != 2) throw new JSONException("Invalid direct key context.");
            return new Models.ChatKeyContext(conversationId, keyId, type,
                    object.getString("publicSalt"), List.of(parseRemoteDevice(accounts.getJSONObject(0)),
                    parseRemoteDevice(accounts.getJSONObject(1))), null, null, object.toString());
        }
        if (!"GROUP".equals(type)) throw new JSONException("Invalid conversation key type.");
        JSONObject envelope = object.getJSONObject("recipientEnvelope");
        return new Models.ChatKeyContext(conversationId, keyId, type, null, List.of(),
                parseRemoteDevice(object.getJSONObject("senderDevice")),
                new MessageCrypto.KeyEnvelope(UUID.fromString(envelope.getString("recipientDeviceId")),
                        envelope.getString("hkdfSalt"), envelope.getString("nonce"), envelope.getString("encryptedContentKey")),
                null);
    }

    private static LoginResult parseLoginResult(JSONObject object) throws Exception {
        if ("MFA_REQUIRED".equals(object.optString("status"))) {
            return new LoginResult(null, object.getString("challengeToken"), null);
        }
        if ("DEVICE_SWITCH_REQUIRED".equals(object.optString("status"))) {
            return new LoginResult(null, null, object.getString("deviceSwitchToken"));
        }
        return new LoginResult(parseSession(object), null, null);
    }

    private static Models.DeviceSwitchStatus parseDeviceSwitchStatus(JSONObject object) throws Exception {
        JSONObject source = object.getJSONObject("sourceDevice");
        Models.RemoteDevice sourceDevice = parseRemoteDevice(source);
        return new Models.DeviceSwitchStatus(object.getString("status"),
                UUID.fromString(object.getString("userId")), UUID.fromString(object.getString("deviceId")),
                UUID.fromString(object.getString("requestId")), sourceDevice,
                object.optString("accountPublicKey", null), object.optInt("accountKeyVersion", 0),
                object.optBoolean("accountKeyConfirmed", false),
                object.optBoolean("sourceApproved", false));
    }

    private static Models.DeviceSwitchManifest parseDeviceSwitchManifest(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("conversations");
        List<Models.ConversationHistoryExpectation> conversations = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            conversations.add(new Models.ConversationHistoryExpectation(
                    UUID.fromString(item.getString("conversationId")),
                    item.getInt("messageCount"),
                    item.getLong("lastSequence")));
        }
        return new Models.DeviceSwitchManifest(
                object.getInt("totalConversationKeys"),
                object.getInt("totalMessages"), conversations);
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
            profiles.add(parseSearchProfile(array.getJSONObject(index)));
        }
        return profiles;
    }

    private static Models.Profile parseSearchProfile(JSONObject item) throws Exception {
        String avatarUpdatedAt = item.isNull("avatarUpdatedAt") ? "" : item.optString("avatarUpdatedAt", "");
        return new Models.Profile(
                UUID.fromString(item.getString("id")),
                item.getString("handle"),
                item.getString("displayName"),
                "", false, "", false, "", "",
                item.isNull("birthDate") ? "" : item.optString("birthDate", ""),
                item.isNull("gender") ? "" : item.optString("gender", ""),
                item.optBoolean("hasAvatar", false),
                avatarUpdatedAt.isBlank() ? null : Instant.parse(avatarUpdatedAt),
                item.optBoolean("friendRequestSent", false),
                item.optString("friendshipStatus", "UNKNOWN"));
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

    private static List<Models.PushDelivery> parsePushDeliveries(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.PushDelivery> deliveries = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            deliveries.add(new Models.PushDelivery(
                    UUID.fromString(item.getString("messageId")),
                    UUID.fromString(item.getString("conversationId")),
                    item.getLong("sequenceNumber"),
                    item.optString("conversationType", "DIRECT"),
                    item.optString("title", "Tin nhắn mới"),
                    item.optString("groupAvatarId", ""),
                    UUID.fromString(item.getString("senderUserId")),
                    item.optString("senderName", ""),
                    item.optString("packetKind", "TEXT")));
        }
        return deliveries;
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
                object.isNull("keyId") ? null : UUID.fromString(object.getString("keyId")),
                object.getString("status"),
                object.optBoolean("keyReady", false),
                object.optBoolean("keySetupRequired", true),
                memberIds,
                memberDisplayNames,
                latestMessage == null ? 0 : latestMessage.sequenceNumber,
                latestMessage,
                object.isNull("groupAvatarId") ? null : object.optString("groupAvatarId", null),
                parseConversationSettings(object.optJSONObject("settings")),
                object.optLong("unreadCount", 0));
    }

    private static Models.ConversationSettings parseConversationSettings(JSONObject object) throws JSONException {
        if (object == null) return Models.ConversationSettings.DEFAULT;
        return new Models.ConversationSettings(object.getBoolean("notificationsMuted"),
                object.isNull("clearedThroughSequence") ? null : object.getLong("clearedThroughSequence"),
                object.getLong("version"), object.optLong("readThroughSequence", 0));
    }

    private static List<Models.RemoteDevice> parseRemoteDevices(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.RemoteDevice> devices = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            devices.add(parseRemoteDevice(array.getJSONObject(index)));
        }
        return devices;
    }

    public static Models.RemoteDevice parseRemoteDevice(JSONObject item) throws Exception {
        JSONObject signer = item.optJSONObject("accountKeySignerDevice");
        String signerId = item.optString("accountKeySignerDeviceId", null);
        return new Models.RemoteDevice(
                UUID.fromString(item.getString("deviceId")),
                UUID.fromString(item.getString("userId")),
                item.getInt("keyVersion"),
                item.getString("fingerprint"),
                item.getString("agreementPublicKey"),
                item.getString("signingPublicKey"),
                item.getString("publicKeySignature"),
                item.optString("accountPublicKey", null),
                item.optInt("accountKeyVersion", 0),
                item.optString("accountKeySignature", null),
                item.optString("accountKeySigningPublicKey", null),
                signerId == null ? null : UUID.fromString(signerId),
                signer == null ? null : parseRemoteDevice(signer));
    }

    private static List<Models.GroupKeyForSync> parseGroupKeysForDeviceSync(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.GroupKeyForSync> keys = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            keys.add(new Models.GroupKeyForSync(
                    UUID.fromString(item.getString("conversationId")),

                    UUID.fromString(item.getString("keyId"))));
        }
        return keys;
    }

    private static List<Models.PendingDeviceSync> parsePendingDeviceSyncs(JSONObject object) throws Exception {
        JSONArray array = object.getJSONArray("_array");
        List<Models.PendingDeviceSync> devices = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.getJSONObject(index);
            String lastActiveAt = item.optString("lastActiveAt", "");
            String requestedAt = item.optString("requestedAt", "");
            devices.add(new Models.PendingDeviceSync(
                    UUID.fromString(item.getString("deviceId")),
                    UUID.fromString(item.getString("requestId")),
                    item.getInt("keyVersion"),
                    item.getString("label"),
                    item.getString("fingerprint"),
                    item.getString("agreementPublicKey"),
                    item.getString("signingPublicKey"),
                    item.getString("publicKeySignature"),
                    item.optString("city", ""),
                    item.optString("country", ""),
                    lastActiveAt.isBlank() ? null : Instant.parse(lastActiveAt),
                    requestedAt.isBlank() ? null : Instant.parse(requestedAt)));
        }
        return devices;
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
        if ("CALL_HISTORY".equals(object.getString("packetKind"))) {
            JSONObject history = object.getJSONObject("callHistory");
            Models.CallOutcome outcome = Models.CallOutcome.valueOf(history.getString("outcome"));
            if (outcome == Models.CallOutcome.FAILED && "RECIPIENT_BUSY".equals(history.optString("reason"))) {
                outcome = Models.CallOutcome.BUSY;
            }
            return Models.WireMessage.fromCallHistory(UUID.fromString(object.getString("id")),
                    UUID.fromString(object.getString("senderDeviceId")), UUID.fromString(object.getString("senderUserId")),
                    object.getLong("sequenceNumber"), object.getString("createdAt"),
                    new Models.CallHistory(Models.CallMedia.valueOf(history.getString("mediaKind")), outcome,
                            outcome == Models.CallOutcome.COMPLETED ? history.getInt("durationSeconds") : 0));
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

                object.getLong("sequenceNumber"),
                UUID.fromString(object.getString("keyId")),
                object.getString("packetKind"),
                object.getString("nonce"),
                object.getString("ciphertext"),
                object.getString("createdAt"),
                attachmentIds, object.optString("contextNonce", null), object.optString("contextCiphertext", null),
                object.optString("recalledAt", null));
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

    public void closeAfterPendingRequests() {
        io.shutdown();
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
        private final String etag;

        private HttpResponse(int status, byte[] body, String etag) {
            this.status = status;
            this.body = body;
            this.etag = etag;
        }
    }
}
