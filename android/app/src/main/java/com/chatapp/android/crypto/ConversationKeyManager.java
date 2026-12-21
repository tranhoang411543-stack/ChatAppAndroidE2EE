package com.chatapp.android.crypto;

import android.content.Context;
import android.content.SharedPreferences;

import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.ConversationKeyStore;

import org.json.JSONObject;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Resolves the same conversation key for sending and reading text, metadata and file chunks. */
public final class ConversationKeyManager {
    public record WriteKey(UUID keyId, byte[] bytes) implements AutoCloseable {
        @Override public void close() { Arrays.fill(bytes, (byte) 0); }
    }

    public record PreparedSend(WriteKey key, UUID reservationId, UUID messageId, UUID attachmentId,
            List<String> nonces) {}

    private final ApiClient api;
    private final DeviceIdentityManager identities;
    private final AccountIdentityManager accounts;
    private final DeviceTrustStore trust;
    private final ConversationKeyStore groupKeys;
    private final SharedPreferences publicContexts;

    public ConversationKeyManager(Context context, ApiClient api, DeviceIdentityManager identities,
            AccountIdentityManager accounts, DeviceTrustStore trust, ConversationKeyStore groupKeys) {
        this.api = api;
        this.identities = identities;
        this.accounts = accounts;
        this.trust = trust;
        this.groupKeys = groupKeys;
        this.publicContexts = context.getApplicationContext().getSharedPreferences("chat_key_contexts", Context.MODE_PRIVATE);
    }

    public void clearPublicContexts() { publicContexts.edit().clear().apply(); }

    public void ensureCurrent(Models.Conversation conversation, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity, ApiClient.Callback<WriteKey> callback) {
        ensureCurrent(conversation, userId, identity, true, callback);
    }

    private void ensureCurrent(Models.Conversation conversation, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity, boolean retry, ApiClient.Callback<WriteKey> callback) {
        if (!isCurrent(userId, identity)) {
            callback.onFailure(localFailure("ACCOUNT_SESSION_CHANGED"));
            return;
        }
        String accountId = userId.toString();
        if ("DIRECT".equals(conversation.type)) {
            api.ensureDirectKey(conversation.id, accountId, new ApiClient.Callback<>() {
                @Override public void onSuccess(Models.ChatKeyContext context) {
                    byte[] key;
                    try {
                        requireCurrent(userId, identity);
                        validateContext(context, conversation.id, context.keyId());
                        if (!"DIRECT".equals(context.type()) || conversation.memberUserIds.size() != 2
                                || !Set.copyOf(conversation.memberUserIds).equals(
                                        Set.of(context.accounts().get(0).userId, context.accounts().get(1).userId))) {
                            throw new GeneralSecurityException("Unexpected direct chat members.");
                        }
                        key = resolve(context, userId, identity);
                    } catch (Exception failure) {
                        callback.onFailure(keyFailure(failure));
                        return;
                    }
                    callback.onSuccess(new WriteKey(context.keyId(), key));
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
            });
            return;
        }
        api.chatKeyState(conversation.id, accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.ChatWriteState state) {
                if (!isCurrent(userId, identity) || !"GROUP".equals(state.type())) {
                    callback.onFailure(localFailure("ACCOUNT_SESSION_CHANGED"));
                    return;
                }
                if (state.keyId() == null) {
                    createGroupKey(conversation, userId, identity, retry, callback);
                    return;
                }
                keyForId(conversation.id, state.keyId(), identity, new ApiClient.Callback<>() {
                    @Override public void onSuccess(byte[] bytes) {
                        callback.onSuccess(new WriteKey(state.keyId(), bytes));
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    private void createGroupKey(Models.Conversation conversation, UUID userId, DeviceIdentityManager.DeviceIdentity identity,
            boolean retry, ApiClient.Callback<WriteKey> callback) {
        api.recipientDevices(conversation.id, new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.RemoteDevice> devices) {
                byte[] key = MessageCrypto.newConversationKey();
                try {
                    requireCurrent(userId, identity);
                    trust.verifyAndPin(identity, devices);
                    UUID keyId = UUID.randomUUID();
                    List<MessageCrypto.RecipientDevice> recipients = new ArrayList<>(devices.size());
                    for (Models.RemoteDevice device : devices) recipients.add(device.toRecipientDevice());
                    var envelopes = MessageCrypto.wrapGroupKey(key, identities, identity, conversation.id, keyId,
                            recipients);
                    api.createGroupKey(conversation.id, keyId, envelopes,
                            userId.toString(), new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) {
                            try {
                                requireCurrent(userId, identity);
                                groupKeys.save(identity.deviceId(), keyId, key);
                            } catch (Exception failure) {
                                Arrays.fill(key, (byte) 0);
                                callback.onFailure(keyFailure(failure));
                                return;
                            }
                            callback.onSuccess(new WriteKey(keyId, key));
                        }
                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            Arrays.fill(key, (byte) 0);
                            if (retry && "CONVERSATION_KEY_ALREADY_SET".equals(failure.code())) {
                                ensureCurrent(conversation, userId, identity, false, callback);
                            } else callback.onFailure(failure);
                        }
                    });
                } catch (Exception failure) {
                    Arrays.fill(key, (byte) 0);
                    callback.onFailure(keyFailure(failure));
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    public void prepareSend(Models.Conversation conversation, UUID userId, DeviceIdentityManager.DeviceIdentity identity,
            boolean attachment, ApiClient.Callback<PreparedSend> callback) {
        prepareSend(conversation, userId, identity, attachment, false, callback);
    }

    public void prepareSend(Models.Conversation conversation, UUID userId, DeviceIdentityManager.DeviceIdentity identity,
            boolean attachment, boolean withContext, ApiClient.Callback<PreparedSend> callback) {
        prepareSend(conversation, userId, identity, UUID.randomUUID(), attachment ? UUID.randomUUID() : null,
                null, false, withContext, true, callback);
    }

    public void prepareAttachmentUpload(Models.Conversation conversation, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity, UUID messageId, UUID attachmentId,
            ApiClient.Callback<PreparedSend> callback) {
        prepareSend(conversation, userId, identity, messageId, attachmentId, null, true, false, true, callback);
    }

    public void prepareReaction(Models.Conversation conversation, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity, UUID targetMessageId, ApiClient.Callback<PreparedSend> callback) {
        prepareSend(conversation, userId, identity, UUID.randomUUID(), null, targetMessageId,
                false, false, true, callback);
    }

    private void prepareSend(Models.Conversation conversation, UUID userId, DeviceIdentityManager.DeviceIdentity identity,
            UUID messageId, UUID attachmentId, UUID targetMessageId, boolean chunkedAttachment, boolean withContext, boolean retry,
            ApiClient.Callback<PreparedSend> callback) {
        ensureCurrent(conversation, userId, identity, new ApiClient.Callback<>() {
            @Override public void onSuccess(WriteKey key) {
                int payloadNonceCount = attachmentId == null ? 1 : AttachmentCrypto.LEGACY_CHUNK_COUNT + 1;
                List<String> nonces = MessageCrypto.newNonces(chunkedAttachment ? 2 : payloadNonceCount + (withContext ? 1 : 0));
                api.reserveChatNonces(conversation.id, key.keyId(), messageId, attachmentId, targetMessageId, chunkedAttachment,
                        nonces, userId.toString(), new ApiClient.Callback<>() {
                    @Override public void onSuccess(UUID reservationId) {
                        if (!isCurrent(userId, identity)) {
                            key.close();
                            callback.onFailure(localFailure("ACCOUNT_SESSION_CHANGED"));
                            return;
                        }
                        callback.onSuccess(new PreparedSend(key, reservationId, messageId, attachmentId, nonces));
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        key.close();
                        if (retry && ("CHAT_KEY_CHANGED".equals(failure.code()) || "CHAT_NONCE_REUSED".equals(failure.code()))) {
                            prepareSend(conversation, userId, identity, messageId, attachmentId, targetMessageId,
                                    chunkedAttachment, withContext, false, callback);
                        } else callback.onFailure(failure);
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    public byte[] loadLocal(UUID conversationId, UUID keyId, DeviceIdentityManager.DeviceIdentity identity,
            UUID userId) throws Exception {
        requireCurrent(userId, identity);
        byte[] key = groupKeys.load(identity.deviceId(), keyId);
        if (key != null) return key;
        String serialized = publicContexts.getString(contextName(userId, conversationId, keyId), null);
        if (serialized == null) return null;
        Models.ChatKeyContext context = ApiClient.parseChatKeyContext(new JSONObject(serialized));
        validateContext(context, conversationId, keyId);
        return resolve(context, userId, identity);
    }

    public void keyForId(UUID conversationId, UUID keyId, DeviceIdentityManager.DeviceIdentity identity,
            ApiClient.Callback<byte[]> callback) {
        Session session = api.currentSessionOrNull();
        if (session == null || identity == null || !session.deviceId().equals(identity.deviceId())) {
            callback.onFailure(localFailure("ACCOUNT_SESSION_CHANGED"));
            return;
        }
        UUID account = session.userId();
        byte[] local;
        try {
            local = loadLocal(conversationId, keyId, identity, account);
        } catch (SecurityException failure) {
            callback.onFailure(keyFailure(failure));
            return;
        } catch (Exception missing) {
            local = null;
        }
        if (local != null) {
            callback.onSuccess(local);
            return;
        }
        api.chatKeyContext(conversationId, keyId, account.toString(), new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.ChatKeyContext context) {
                byte[] bytes;
                try {
                    requireCurrent(account, identity);
                    validateContext(context, conversationId, keyId);
                    bytes = resolve(context, account, identity);
                } catch (Exception failure) {
                    callback.onFailure(keyFailure(failure));
                    return;
                }
                callback.onSuccess(bytes);
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    /** The QR target must unwrap its own group envelope before acknowledging it. */
    public void restoreGroupKey(UUID conversationId, UUID keyId, DeviceIdentityManager.DeviceIdentity identity,
            ApiClient.Callback<Void> callback) {
        api.chatKeyContext(conversationId, keyId, null, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.ChatKeyContext context) {
                try {
                    validateContext(context, conversationId, keyId);
                    if (!"GROUP".equals(context.type())) throw new GeneralSecurityException("Group key required.");
                    byte[] key = resolveGroup(context, identity);
                    Arrays.fill(key, (byte) 0);
                    api.acknowledgeConversationKey(conversationId, keyId, callback);
                } catch (Exception failure) {
                    callback.onFailure(keyFailure(failure));
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    private byte[] resolve(Models.ChatKeyContext context, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity) throws Exception {
        if ("GROUP".equals(context.type())) return resolveGroup(context, identity);
        Models.RemoteDevice own = null;
        Models.RemoteDevice peer = null;
        for (Models.RemoteDevice entry : context.accounts()) {
            if (userId.equals(entry.userId)) own = entry;
            else peer = entry;
        }
        if (own == null || peer == null) throw new GeneralSecurityException("Direct key participants are incomplete.");
        byte[] ownSpki = DeviceIdentityManager.verifyRemoteAccountKeyBundle(own);
        byte[] peerSpki = DeviceIdentityManager.verifyRemoteAccountKeyBundle(peer);
        byte[] ownLocal = accounts.publicKey(userId);
        if (ownLocal == null || !MessageDigest.isEqual(ownSpki, ownLocal)) {
            throw new GeneralSecurityException("Local account key does not match the conversation.");
        }
        trust.verifyAndPin(identity, List.of(own.accountKeySignerDevice, peer.accountKeySignerDevice));
        trust.verifyAndPinAccountKey(userId, peer.userId, peerSpki);
        byte[] secret = accounts.deriveSharedSecret(userId, peerSpki);
        try {
            byte[] key = MessageCrypto.directKey(secret, Base64Url.decode(context.publicSalt()), context.conversationId(),
                    context.keyId(), userId, ownSpki, peer.userId, peerSpki);
            publicContexts.edit().putString(contextName(userId, context.conversationId(), context.keyId()),
                    context.serialized()).apply();
            return key;
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private byte[] resolveGroup(Models.ChatKeyContext context, DeviceIdentityManager.DeviceIdentity identity) throws Exception {
        trust.verifyAndPin(identity, List.of(context.senderDevice()));
        byte[] key = MessageCrypto.unwrapGroupKey(identities, identity.deviceId(), context.senderDevice().toRecipientDevice(),
                context.conversationId(), context.keyId(), context.recipientEnvelope());
        try {
            groupKeys.save(identity.deviceId(), context.keyId(), key);
            return key;
        } catch (Exception failure) {
            Arrays.fill(key, (byte) 0);
            throw failure;
        }
    }

    private static void validateContext(Models.ChatKeyContext context, UUID conversationId, UUID keyId)
            throws GeneralSecurityException {
        if (context == null || !conversationId.equals(context.conversationId()) || !keyId.equals(context.keyId())) {
            throw new GeneralSecurityException("Unexpected chat key context.");
        }
    }

    private static String contextName(UUID accountId, UUID conversationId, UUID keyId) {
        return accountId + ":" + conversationId + ":" + keyId;
    }

    private boolean isCurrent(UUID account, DeviceIdentityManager.DeviceIdentity identity) {
        Session session = api.currentSessionOrNull();
        return account != null && identity != null && session != null
                && account.equals(session.userId()) && identity.deviceId().equals(session.deviceId());
    }

    private void requireCurrent(UUID account, DeviceIdentityManager.DeviceIdentity identity) throws GeneralSecurityException {
        if (!isCurrent(account, identity)) throw new GeneralSecurityException("Chat session changed.");
    }

    private static ApiClient.ApiFailure keyFailure(Exception failure) {
        return localFailure(failure instanceof SecurityException ? "CHAT_FINGERPRINT_CHANGED" : "CHAT_KEY_UNAVAILABLE");
    }

    private static ApiClient.ApiFailure localFailure(String code) {
        return new ApiClient.ApiFailure(0, code, "Kh\u00f4ng th\u1ec3 m\u1edf kh\u00f3a cu\u1ed9c tr\u00f2 chuy\u1ec7n.");
    }
}
