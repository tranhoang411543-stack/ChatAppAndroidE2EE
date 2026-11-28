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

/** Creates or loads one root key per conversation membership version. */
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
        ensureCurrent(conversation, null, identity, callback);
    }

    public void ensureCurrent(Models.Conversation conversation, UUID currentUserId,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        boolean isGroup = "GROUP".equals(conversation.type);
        boolean isGroupOwner = currentUserId != null && currentUserId.equals(conversation.ownerUserId);
        boolean isRotatingMember = isGroup && conversation.membershipVersion > 1
                && currentUserId != null && conversation.memberUserIds.contains(currentUserId);
        boolean mayCreateMissingEpoch = !isGroup || isGroupOwner || isRotatingMember;
        boolean requireAcknowledgement = !isGroup;
        if (isRotatingMember && conversation.keySetupRequired) {
            // A member who remains after a departure generates fresh key material.
            createEpoch(conversation.id, conversation.membershipVersion, identity, false, callback);
            return;
        }
        loadVersion(conversation.id, conversation.membershipVersion, identity,
                mayCreateMissingEpoch, requireAcknowledgement, callback);
    }

    public void keyForVersion(UUID conversationId, long membershipVersion,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        loadVersion(conversationId, membershipVersion, identity, false, false, callback);
    }

    public void ensureVersion(UUID conversationId, long membershipVersion,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        // A device switch must prove that this device can unwrap the envelope addressed to it.
        // Local keys and acknowledgement markers may belong to a previous device identity.
        acknowledged.remove(conversationId + ":" + membershipVersion);
        try {
            keyStore.clearAcknowledgement(conversationId, membershipVersion);
        } catch (IOException exception) {
            callback.onFailure(localFailure("CONVERSATION_KEY_ACK_CLEAR_FAILED"));
            return;
        }
        api.conversationKeyEnvelope(conversationId, membershipVersion, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.ConversationKeyEnvelope value) {
                if (value == null || identity == null || !conversationId.equals(value.conversationId)
                        || value.membershipVersion != membershipVersion || value.envelope == null
                        || !identity.deviceId().equals(value.envelope.recipientDeviceId())) {
                    callback.onFailure(localFailure("CONVERSATION_KEY_ENVELOPE_INVALID"));
                    return;
                }
                unwrapAndStore(value, identity, true, true, callback);
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                callback.onFailure(failure);
            }
        });
    }

    /** Uses a caller-derived direct-chat key, storing an ECDH-wrapped epoch for offline recipients. */
    public void ensureDerivedVersion(Models.Conversation conversation,
            DeviceIdentityManager.DeviceIdentity identity, byte[] derivedRootKey, Callback callback) {
        if (conversation == null || identity == null || derivedRootKey == null || derivedRootKey.length != 32) {
            callback.onFailure(localFailure("CONVERSATION_KEY_SETUP_FAILED"));
            return;
        }
        byte[] candidate = derivedRootKey.clone();
        loadVersion(conversation.id, conversation.membershipVersion, identity, false, false,
                new Callback() {
                    @Override public void onSuccess(byte[] existingKey) {
                        java.util.Arrays.fill(candidate, (byte) 0);
                        callback.onSuccess(existingKey);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if ("CONVERSATION_KEY_ENVELOPE_NOT_FOUND".equals(failure.code())) {
                            createEpoch(conversation.id, conversation.membershipVersion, identity,
                                    candidate, true, callback);
                            java.util.Arrays.fill(candidate, (byte) 0);
                        } else {
                            java.util.Arrays.fill(candidate, (byte) 0);
                            callback.onFailure(failure);
                        }
                    }
                });
    }

    /** Local-only key access for queueing an encrypted text message while offline. */
    public byte[] loadKeyForOffline(Models.Conversation conversation, long membershipVersion)
            throws GeneralSecurityException, IOException {
        return "GROUP".equals(conversation.type)
                ? keyStore.load(conversation.id, membershipVersion)
                : keyStore.loadAcknowledged(conversation.id, membershipVersion);
    }

    private void loadVersion(UUID conversationId, long version, DeviceIdentityManager.DeviceIdentity identity,
            boolean initializeWhenMissing, boolean requireAcknowledgement, Callback callback) {
        try {
            byte[] cached = keyStore.load(conversationId, version);
            if (cached != null) {
                // History reads can use a locally stored key without an ACK. Direct conversations
                // still require an ACK before send; fixed-membership groups use envelope coverage.
                if (initializeWhenMissing && requireAcknowledgement) {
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
                unwrapAndStore(value, identity, requireAcknowledgement, callback);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if (initializeWhenMissing && "CONVERSATION_KEY_ENVELOPE_NOT_FOUND".equals(failure.code())) {
                    createEpoch(conversationId, version, identity, requireAcknowledgement, callback);
                } else {
                    callback.onFailure(failure);
                }
            }
        });
    }

    private void createEpoch(UUID conversationId, long version,
            DeviceIdentityManager.DeviceIdentity identity, boolean requireAcknowledgement, Callback callback) {
        byte[] rootKey = MessageCrypto.newConversationKey();
        createEpoch(conversationId, version, identity, rootKey, requireAcknowledgement, callback);
        java.util.Arrays.fill(rootKey, (byte) 0);
    }

    private void createEpoch(UUID conversationId, long version,
            DeviceIdentityManager.DeviceIdentity identity, byte[] candidateRootKey,
            boolean requireAcknowledgement, Callback callback) {
        byte[] rootKey = candidateRootKey.clone();
        api.recipientDevices(conversationId, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.RemoteDevice> remoteDevices) {
                try {
                    trustStore.verifyAndPin(identity, remoteDevices);
                    LinkedHashMap<UUID, MessageCrypto.RecipientDevice> recipients = new LinkedHashMap<>();
                    for (Models.RemoteDevice remote : remoteDevices) recipients.put(remote.deviceId, remote.toRecipientDevice());
                    recipients.putIfAbsent(identity.deviceId(), new MessageCrypto.RecipientDevice(
                            identity.deviceId(), identity.agreementPublicKey()));
                    UUID epochId = UUID.randomUUID();
                    List<MessageCrypto.KeyEnvelope> envelopes = MessageCrypto.createConversationKeyEnvelopes(
                            rootKey, identity, conversationId, epochId, version, recipients.values());
                    byte[] generatedRootKey = rootKey;
                    api.createConversationKeyEpoch(conversationId, version, epochId, envelopes, new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(Void ignored) {
                            try {
                                keyStore.save(conversationId, version, generatedRootKey);
                                if (requireAcknowledgement) {
                                    acknowledge(conversationId, version, generatedRootKey, callback);
                                } else {
                                    callback.onSuccess(generatedRootKey);
                                }
                            } catch (Exception exception) {
                                java.util.Arrays.fill(generatedRootKey, (byte) 0);
                                callback.onFailure(localFailure("LOCAL_CONVERSATION_KEY_SAVE_FAILED"));
                            }
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            java.util.Arrays.fill(generatedRootKey, (byte) 0);
                            if ("CONVERSATION_KEY_ALREADY_SET".equals(failure.code())) {
                                loadVersion(conversationId, version, identity, false, requireAcknowledgement, callback);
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
                java.util.Arrays.fill(rootKey, (byte) 0);
                callback.onFailure(failure);
            }
        });
    }

    private void unwrapAndStore(Models.ConversationKeyEnvelope value,
            DeviceIdentityManager.DeviceIdentity identity, boolean requireAcknowledgement, Callback callback) {
        unwrapAndStore(value, identity, requireAcknowledgement, false, callback);
    }

    private void unwrapAndStore(Models.ConversationKeyEnvelope value,
            DeviceIdentityManager.DeviceIdentity identity, boolean requireAcknowledgement,
            boolean forceAcknowledgement, Callback callback) {
        byte[] rootKey = null;
        try {
            if (value.envelopeScheme == 2) {
                if (value.senderDevice == null || !value.senderDeviceId.equals(value.senderDevice.deviceId)) {
                    throw new GeneralSecurityException("The group key sender is missing.");
                }
                trustStore.verifyAndPin(identity, List.of(value.senderDevice));
                byte[] declaredKey = Base64Url.decode(value.envelope.ephemeralPublicKey());
                byte[] senderKey = Base64Url.decode(value.senderDevice.agreementPublicKey);
                if (!java.security.MessageDigest.isEqual(declaredKey, senderKey)) {
                    throw new GeneralSecurityException("The group key sender does not match its pinned device.");
                }
            } else if (value.envelopeScheme != 1) {
                throw new GeneralSecurityException("The group key envelope scheme is not supported.");
            }
            rootKey = MessageCrypto.unwrapConversationKey(
                    identities, identity, value.conversationId, value.epochId, value.senderDeviceId,
                    value.membershipVersion, value.envelope);
            keyStore.save(value.conversationId, value.membershipVersion, rootKey);
            if (requireAcknowledgement) {
                acknowledge(value.conversationId, value.membershipVersion, rootKey, forceAcknowledgement, callback);
            } else {
                callback.onSuccess(rootKey);
            }
        } catch (Exception exception) {
            if (rootKey != null) java.util.Arrays.fill(rootKey, (byte) 0);
            callback.onFailure(localFailure("CONVERSATION_KEY_UNWRAP_FAILED"));
        }
    }

    private void acknowledge(UUID conversationId, long version, byte[] rootKey, Callback callback) {
        acknowledge(conversationId, version, rootKey, false, callback);
    }

    private void acknowledge(UUID conversationId, long version, byte[] rootKey,
            boolean forceAcknowledgement, Callback callback) {
        String stateKey = conversationId + ":" + version;
        if (!forceAcknowledgement && acknowledged.contains(stateKey)) {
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
