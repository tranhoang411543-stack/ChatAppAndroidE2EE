package com.chatapp.android.crypto;

import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.ConversationKeyStore;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Creates or loads one root key per conversation membership version and acknowledges local storage. */
public final class ConversationKeyManager {
    public interface Callback {
        void onSuccess(byte[] rootKey);

        void onFailure(ApiClient.ApiFailure failure);
    }

    private final ApiClient api;
    private final DeviceIdentityManager identities;
    private final DeviceTrustStore trustStore;
    private final ConversationKeyStore keyStore;
    private final Set<String> acknowledged = ConcurrentHashMap.newKeySet();

    public ConversationKeyManager(ApiClient api, DeviceIdentityManager identities,
            DeviceTrustStore trustStore, ConversationKeyStore keyStore) {
        this.api = api;
        this.identities = identities;
        this.trustStore = trustStore;
        this.keyStore = keyStore;
    }

    public void ensureCurrent(Models.Conversation conversation, DeviceIdentityManager.DeviceIdentity identity,
            Callback callback) {
        loadVersion(conversation.id, conversation.membershipVersion, identity, true, callback);
    }

    public void keyForVersion(UUID conversationId, long membershipVersion,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        loadVersion(conversationId, membershipVersion, identity, false, callback);
    }

    /** Local-only key access for queueing an encrypted text message while offline. */
    public byte[] loadAcknowledgedKeyForOffline(UUID conversationId, long membershipVersion)
            throws GeneralSecurityException, IOException {
        return keyStore.loadAcknowledged(conversationId, membershipVersion);
    }

    private void loadVersion(UUID conversationId, long version, DeviceIdentityManager.DeviceIdentity identity,
            boolean initializeWhenMissing, Callback callback) {
        try {
            byte[] cached = keyStore.load(conversationId, version);
            if (cached != null) {
                // Reading previously synchronized history is a local operation. The server ACK is
                // still required by ensureCurrent() before sending, but must not block decrypting
                // cached messages while the device is offline.
                if (initializeWhenMissing) {
                    try {
                        if (keyStore.isAcknowledged(conversationId, version)) {
                            acknowledged.add(conversationId + ":" + version);
                            callback.onSuccess(cached);
                        } else {
                            acknowledge(conversationId, version, cached, callback);
                        }
                    } catch (RuntimeException exception) {
                        java.util.Arrays.fill(cached, (byte) 0);
                        callback.onFailure(localFailure("CONVERSATION_KEY_ACK_READ_FAILED"));
                    }
                } else {
                    callback.onSuccess(cached);
                }
                return;
            }
        } catch (GeneralSecurityException | IOException exception) {
            keyStore.clear(conversationId, version);
        }
        api.conversationKeyEnvelope(conversationId, version, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Models.ConversationKeyEnvelope value) {
                unwrapAndStore(value, identity, callback);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if (initializeWhenMissing && "CONVERSATION_KEY_ENVELOPE_NOT_FOUND".equals(failure.code())) {
                    createEpoch(conversationId, version, identity, callback);
                } else {
                    callback.onFailure(failure);
                }
            }
        });
    }

    private void createEpoch(UUID conversationId, long version,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        api.recipientDevices(conversationId, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.RemoteDevice> remoteDevices) {
                byte[] rootKey = null;
                try {
                    trustStore.verifyAndPin(identity, remoteDevices);
                    LinkedHashMap<UUID, MessageCrypto.RecipientDevice> recipients = new LinkedHashMap<>();
                    for (Models.RemoteDevice remote : remoteDevices) recipients.put(remote.deviceId, remote.toRecipientDevice());
                    recipients.putIfAbsent(identity.deviceId(), new MessageCrypto.RecipientDevice(
                            identity.deviceId(), identity.agreementPublicKey()));
                    rootKey = MessageCrypto.newConversationKey();
                    UUID epochId = UUID.randomUUID();
                    List<MessageCrypto.KeyEnvelope> envelopes = MessageCrypto.createConversationKeyEnvelopes(
                            rootKey, identity, conversationId, epochId, version, recipients.values());
                    byte[] generatedRootKey = rootKey;
                    api.createConversationKeyEpoch(conversationId, version, epochId, envelopes, new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(Void ignored) {
                            try {
                                keyStore.save(conversationId, version, generatedRootKey);
                                acknowledge(conversationId, version, generatedRootKey, callback);
                            } catch (Exception exception) {
                                java.util.Arrays.fill(generatedRootKey, (byte) 0);
                                callback.onFailure(localFailure("LOCAL_CONVERSATION_KEY_SAVE_FAILED"));
                            }
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            java.util.Arrays.fill(generatedRootKey, (byte) 0);
                            if ("CONVERSATION_KEY_ALREADY_SET".equals(failure.code())) {
                                loadVersion(conversationId, version, identity, false, callback);
                            } else {
                                callback.onFailure(failure);
                            }
                        }
                    });
                } catch (Exception exception) {
                    if (rootKey != null) java.util.Arrays.fill(rootKey, (byte) 0);
                    callback.onFailure(localFailure("CONVERSATION_KEY_SETUP_FAILED"));
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                callback.onFailure(failure);
            }
        });
    }

    private void unwrapAndStore(Models.ConversationKeyEnvelope value,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        byte[] rootKey = null;
        try {
            rootKey = MessageCrypto.unwrapConversationKey(
                    identities, identity, value.conversationId, value.epochId, value.senderDeviceId,
                    value.membershipVersion, value.envelope);
            keyStore.save(value.conversationId, value.membershipVersion, rootKey);
            acknowledge(value.conversationId, value.membershipVersion, rootKey, callback);
        } catch (Exception exception) {
            if (rootKey != null) java.util.Arrays.fill(rootKey, (byte) 0);
            callback.onFailure(localFailure("CONVERSATION_KEY_UNWRAP_FAILED"));
        }
    }

    private void acknowledge(UUID conversationId, long version, byte[] rootKey, Callback callback) {
        String stateKey = conversationId + ":" + version;
        if (acknowledged.contains(stateKey)) {
            callback.onSuccess(rootKey);
            return;
        }
        api.acknowledgeConversationKey(conversationId, version, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                try {
                    keyStore.saveAcknowledgement(conversationId, version);
                    acknowledged.add(stateKey);
                    callback.onSuccess(rootKey);
                } catch (IOException exception) {
                    java.util.Arrays.fill(rootKey, (byte) 0);
                    callback.onFailure(localFailure("CONVERSATION_KEY_ACK_SAVE_FAILED"));
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                java.util.Arrays.fill(rootKey, (byte) 0);
                callback.onFailure(failure);
            }
        });
    }

    private static ApiClient.ApiFailure localFailure(String code) {
        return new ApiClient.ApiFailure(0, code, "Không thể thiết lập khóa mã hóa trên thiết bị này.");
    }
}
