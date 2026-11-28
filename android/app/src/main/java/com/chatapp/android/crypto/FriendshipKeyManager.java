package com.chatapp.android.crypto;

import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.FriendshipKeyStore;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;

/** Derives the static ECDH secret shared by two accepted friends and their direct conversation key. */
public final class FriendshipKeyManager {
    public interface Callback {
        void onSuccess(byte[] key);

        void onFailure(ApiClient.ApiFailure failure);
    }

    private final ApiClient api;
    private final DeviceIdentityManager identities;
    private final AccountIdentityManager accountIdentities;
    private final DeviceTrustStore trustStore;
    private final FriendshipKeyStore keyStore;
    private final ConversationKeyManager conversationKeys;

    public FriendshipKeyManager(ApiClient api, DeviceIdentityManager identities,
            AccountIdentityManager accountIdentities,
            DeviceTrustStore trustStore, FriendshipKeyStore keyStore,
            ConversationKeyManager conversationKeys) {
        this.api = api;
        this.identities = identities;
        this.accountIdentities = accountIdentities;
        this.trustStore = trustStore;
        this.keyStore = keyStore;
        this.conversationKeys = conversationKeys;
    }

    /** Fetches, verifies, derives, and locally stores the pair key after friendship acceptance. */
    public void ensureFriendshipKey(UUID ownUserId, UUID friendUserId,
            DeviceIdentityManager.DeviceIdentity ownIdentity, Callback callback) {
        if (ownUserId == null || friendUserId == null || ownIdentity == null || ownUserId.equals(friendUserId)) {
            callback.onFailure(localFailure("FRIENDSHIP_KEY_INPUT_INVALID"));
            return;
        }
        api.friendKeyBundle(friendUserId, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.RemoteDevice remote) {
                byte[] pairKey = null;
                try {
                    if (remote == null || !friendUserId.equals(remote.userId)) {
                        throw new GeneralSecurityException("Friend public key belongs to another account.");
                    }
                    DeviceIdentityManager.verifyRemoteBundle(remote);
                    trustStore.verifyAndPin(ownIdentity, List.of(remote));
                    boolean accountScoped = remote.accountPublicKey != null;
                    byte[] peerPublic = accountScoped
                            ? DeviceIdentityManager.verifyRemoteAccountKeyBundle(remote)
                            : Base64Url.decode(remote.agreementPublicKey);
                    byte[] sharedSecret = accountScoped
                            ? accountIdentities.deriveSharedSecret(ownUserId, peerPublic)
                            : identities.deriveSharedSecret(ownIdentity.deviceId(), peerPublic);
                    java.util.Arrays.fill(peerPublic, (byte) 0);
                    try {
                        String first = ownUserId.toString().compareTo(friendUserId.toString()) <= 0
                                ? ownUserId.toString() : friendUserId.toString();
                        String second = ownUserId.toString().compareTo(friendUserId.toString()) <= 0
                                ? friendUserId.toString() : ownUserId.toString();
                        String scope = first + "|" + second;
                        byte[] salt = MessageDigest.getInstance("SHA-256").digest(
                                ((accountScoped ? "chatapp-v4-account|friendship-salt|"
                                        : "chatapp-v3|friendship-salt|") + scope).getBytes(StandardCharsets.UTF_8));
                        pairKey = HkdfSha256.derive(sharedSecret, salt,
                                ((accountScoped ? "chatapp-v4-account|friendship-key|"
                                        : "chatapp-v3|friendship-key|") + scope).getBytes(StandardCharsets.UTF_8), 32);
                        java.util.Arrays.fill(salt, (byte) 0);
                    } finally {
                        java.util.Arrays.fill(sharedSecret, (byte) 0);
                    }
                    keyStore.save(ownIdentity.deviceId(), friendUserId, pairKey);
                    callback.onSuccess(pairKey);
                } catch (Exception exception) {
                    if (pairKey != null) java.util.Arrays.fill(pairKey, (byte) 0);
                    callback.onFailure(localFailure("FRIENDSHIP_KEY_SETUP_FAILED"));
                }
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if ("NO_NETWORK".equals(failure.code()) || "NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())) {
                    try {
                        byte[] cached = keyStore.load(ownIdentity.deviceId(), friendUserId);
                        if (cached != null) {
                            callback.onSuccess(cached);
                            return;
                        }
                    } catch (Exception ignored) {
                        // Report the network failure below; the cached key is unavailable.
                    }
                }
                callback.onFailure(failure);
            }
        });
    }

    /** Returns a versioned direct-chat key, creating its wrapped server epoch from ECDH if needed. */
    public void ensureDirectConversationKey(Models.Conversation conversation, UUID ownUserId,
            DeviceIdentityManager.DeviceIdentity ownIdentity, Callback callback) {
        UUID friendUserId = directFriend(conversation, ownUserId);
        if (friendUserId == null) {
            callback.onFailure(localFailure("DIRECT_FRIEND_NOT_FOUND"));
            return;
        }
        conversationKeys.keyForVersion(conversation.id, conversation.membershipVersion, ownIdentity,
                new ConversationKeyManager.Callback() {
                    @Override public void onSuccess(byte[] key) {
                        callback.onSuccess(key);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (!"CONVERSATION_KEY_ENVELOPE_NOT_FOUND".equals(failure.code())) {
                            callback.onFailure(failure);
                            return;
                        }
                        ensureFriendshipKey(ownUserId, friendUserId, ownIdentity, new Callback() {
                            @Override public void onSuccess(byte[] pairKey) {
                                deriveAndEnsureConversationKey(conversation, ownUserId, friendUserId,
                                        ownIdentity, pairKey, callback);
                            }

                            @Override public void onFailure(ApiClient.ApiFailure failure) {
                                callback.onFailure(failure);
                            }
                        });
                    }
                });
    }

    private void deriveAndEnsureConversationKey(Models.Conversation conversation, UUID ownUserId,
            UUID friendUserId, DeviceIdentityManager.DeviceIdentity ownIdentity,
            byte[] pairKey, Callback callback) {
        byte[] directKey = null;
        try {
            directKey = deriveConversationKey(pairKey, conversation.id,
                    conversation.membershipVersion, ownUserId, friendUserId);
            conversationKeys.ensureDerivedVersion(conversation, ownIdentity, directKey,
                    new ConversationKeyManager.Callback() {
                        @Override public void onSuccess(byte[] key) {
                            callback.onSuccess(key);
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            callback.onFailure(failure);
                        }
                    });
        } catch (Exception exception) {
            callback.onFailure(localFailure("DIRECT_CONVERSATION_KEY_FAILED"));
        } finally {
            java.util.Arrays.fill(pairKey, (byte) 0);
            if (directKey != null) java.util.Arrays.fill(directKey, (byte) 0);
        }
    }

    private static UUID directFriend(Models.Conversation conversation, UUID ownUserId) {
        if (conversation == null || !"DIRECT".equals(conversation.type) || ownUserId == null) return null;
        for (UUID member : conversation.memberUserIds) if (!ownUserId.equals(member)) return member;
        return null;
    }

    private static byte[] deriveConversationKey(byte[] pairKey, UUID conversationId,
            long membershipVersion, UUID firstUserId, UUID secondUserId) throws GeneralSecurityException {
        String first = firstUserId.toString().compareTo(secondUserId.toString()) <= 0
                ? firstUserId.toString() : secondUserId.toString();
        String second = firstUserId.toString().compareTo(secondUserId.toString()) <= 0
                ? secondUserId.toString() : firstUserId.toString();
        String context = conversationId + "|" + membershipVersion + "|" + first + "|" + second;
        byte[] salt = MessageDigest.getInstance("SHA-256").digest(
                ("chatapp-v3|direct-conversation-salt|" + context).getBytes(StandardCharsets.UTF_8));
        try {
            return HkdfSha256.derive(pairKey, salt,
                    ("chatapp-v3|direct-conversation-key|" + context).getBytes(StandardCharsets.UTF_8),
                    MessageCrypto.CONVERSATION_KEY_BYTES);
        } finally {
            java.util.Arrays.fill(salt, (byte) 0);
        }
    }

    private static ApiClient.ApiFailure localFailure(String code) {
        return new ApiClient.ApiFailure(0, code, "Không thể thiết lập khóa chat an toàn trên thiết bị này.");
    }
}
