package com.chatapp.android.model;

import com.chatapp.android.GroupAvatarCatalog;

import com.chatapp.android.crypto.MessageCrypto;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import java.util.UUID;

/** Small immutable UI/network models; plaintext is never stored in these wire models. */
public final class Models {
    private Models() {
    }

    public static final class Profile {
        public final UUID id;
        public final String handle;
        public final String displayName;
        public final String email;
        public final boolean emailVerified;
        public final String phoneE164;
        public final boolean phoneVerified;
        public final String pendingPhoneE164;
        public final String bio;
        public final String birthDate;
        public final String gender;
        public final boolean hasAvatar;
        public final Instant avatarUpdatedAt;
        public final boolean friendRequestSent;
        public final String friendshipStatus;

        public Profile(
                UUID id,
                String handle,
                String displayName,
                String email,
                boolean emailVerified,
                String phoneE164,
                boolean phoneVerified,
                String pendingPhoneE164,
                String bio,
                String birthDate,
                String gender,
                boolean hasAvatar,
                Instant avatarUpdatedAt) {
            this(id, handle, displayName, email, emailVerified, phoneE164, phoneVerified,
                    pendingPhoneE164, bio, birthDate, gender, hasAvatar, avatarUpdatedAt, false);
        }

        public Profile(
                UUID id,
                String handle,
                String displayName,
                String email,
                boolean emailVerified,
                String phoneE164,
                boolean phoneVerified,
                String pendingPhoneE164,
                String bio,
                String birthDate,
                String gender,
                boolean hasAvatar,
                Instant avatarUpdatedAt,
                boolean friendRequestSent) {
            this(id, handle, displayName, email, emailVerified, phoneE164, phoneVerified,
                    pendingPhoneE164, bio, birthDate, gender, hasAvatar, avatarUpdatedAt,
                    friendRequestSent, "UNKNOWN");
        }

        public Profile(
                UUID id,
                String handle,
                String displayName,
                String email,
                boolean emailVerified,
                String phoneE164,
                boolean phoneVerified,
                String pendingPhoneE164,
                String bio,
                String birthDate,
                String gender,
                boolean hasAvatar,
                Instant avatarUpdatedAt,
                boolean friendRequestSent,
                String friendshipStatus) {
            this.id = id;
            this.handle = handle;
            this.displayName = displayName;
            this.email = email;
            this.emailVerified = emailVerified;
            this.phoneE164 = phoneE164;
            this.phoneVerified = phoneVerified;
            this.pendingPhoneE164 = pendingPhoneE164;
            this.bio = bio;
            this.birthDate = birthDate;
            this.gender = gender;
            this.hasAvatar = hasAvatar;
            this.avatarUpdatedAt = avatarUpdatedAt;
            this.friendRequestSent = friendRequestSent;
            this.friendshipStatus = friendshipStatus == null ? "UNKNOWN" : friendshipStatus;
        }
    }

    public static final class ActiveDevice {
        public final UUID deviceId;
        public final String label;
        public final String city;
        public final String country;
        public final Instant firstLoggedInAt;
        public final Instant lastActiveAt;
        public final int activeSessionCount;
        public final boolean currentDevice;

        public ActiveDevice(
                UUID deviceId,
                String label,
                String city,
                String country,
                Instant firstLoggedInAt,
                Instant lastActiveAt,
                int activeSessionCount,
                boolean currentDevice) {
            this.deviceId = deviceId;
            this.label = label;
            this.city = city;
            this.country = country;
            this.firstLoggedInAt = firstLoggedInAt;
            this.lastActiveAt = lastActiveAt;
            this.activeSessionCount = activeSessionCount;
            this.currentDevice = currentDevice;
        }
    }

    public static final class EmailVerificationPending {
        public final String email;
        public final Instant expiresAt;

        public EmailVerificationPending(String email, Instant expiresAt) {
            this.email = email;
            this.expiresAt = expiresAt;
        }
    }

    public static final class PhoneVerificationRequest {
        public final String phoneE164;
        public final Instant expiresAt;
        public final boolean alreadyVerified;

        public PhoneVerificationRequest(String phoneE164, Instant expiresAt, boolean alreadyVerified) {
            this.phoneE164 = phoneE164;
            this.expiresAt = expiresAt;
            this.alreadyVerified = alreadyVerified;
        }
    }

    public static final class LocalDemoSmsCode {
        public final String phoneE164;
        public final String code;
        public final Instant expiresAt;

        public LocalDemoSmsCode(String phoneE164, String code, Instant expiresAt) {
            this.phoneE164 = phoneE164;
            this.code = code;
            this.expiresAt = expiresAt;
        }
    }

    public static final class Friend {
        public final UUID userId;
        public final String handle;
        public final String displayName;
        public final String status;
        public final boolean incomingRequest;

        public Friend(UUID userId, String handle, String displayName, String status, boolean incomingRequest) {
            this.userId = userId;
            this.handle = handle;
            this.displayName = displayName;
            this.status = status;
            this.incomingRequest = incomingRequest;
        }
    }

    public record ConversationSettings(boolean notificationsMuted, Long clearedThroughSequence, long version,
            long readThroughSequence) {
        public static final ConversationSettings DEFAULT = new ConversationSettings(false, null, 0);

        public ConversationSettings(boolean notificationsMuted, Long clearedThroughSequence, long version) {
            this(notificationsMuted, clearedThroughSequence, version, 0);
        }

        public boolean hidesSequence(long sequence) {
            return clearedThroughSequence != null && sequence <= clearedThroughSequence;
        }
    }

    public static final class Conversation {
        public final UUID id;
        public final String type;
        public final String title;
        public final String groupAvatarId;
        public final UUID ownerUserId;
        public final UUID keyId;
        public final String status;
        public final boolean keyReady;
        public final boolean keySetupRequired;
        public final List<UUID> memberUserIds;
        public final Map<UUID, String> memberDisplayNames;
        public final long latestSequence;
        public final WireMessage latestMessage;
        public final ConversationSettings settings;
        public final long unreadCount;

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                UUID keyId,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                WireMessage latestMessage) {
            this(id, type, title, ownerUserId, keyId, status, keyReady, keySetupRequired,
                    memberUserIds, memberDisplayNames,
                    latestMessage == null ? 0 : latestMessage.sequenceNumber, latestMessage, null);
        }

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                UUID keyId,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                long latestSequence,
                WireMessage latestMessage) {
            this(id, type, title, ownerUserId, keyId, status, keyReady, keySetupRequired,
                    memberUserIds, memberDisplayNames, latestSequence, latestMessage, null);
        }

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                UUID keyId,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                long latestSequence,
                WireMessage latestMessage,
                String groupAvatarId) {
            this(id, type, title, ownerUserId, keyId, status, keyReady, keySetupRequired,
                    memberUserIds, memberDisplayNames, latestSequence, latestMessage, groupAvatarId,
                    ConversationSettings.DEFAULT);
        }

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                UUID keyId,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                long latestSequence,
                WireMessage latestMessage,
                String groupAvatarId,
                ConversationSettings settings) {
            this(id, type, title, ownerUserId, keyId, status, keyReady, keySetupRequired,
                    memberUserIds, memberDisplayNames, latestSequence, latestMessage, groupAvatarId, settings, 0);
        }

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                UUID keyId,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                long latestSequence,
                WireMessage latestMessage,
                String groupAvatarId,
                ConversationSettings settings,
                long unreadCount) {
            this.id = id;
            this.type = type;
            this.title = title;
            this.groupAvatarId = "GROUP".equals(type) ? GroupAvatarCatalog.normalizeId(groupAvatarId) : null;
            this.ownerUserId = ownerUserId;
            this.keyId = keyId;
            this.status = status;
            this.keyReady = keyReady;
            this.keySetupRequired = keySetupRequired;
            this.memberUserIds = List.copyOf(memberUserIds);
            this.memberDisplayNames = Map.copyOf(memberDisplayNames);
            this.latestSequence = latestSequence;
            this.latestMessage = latestMessage;
            this.settings = settings;
            this.unreadCount = Math.max(0, unreadCount);
        }

        public String displayName() {
            return title == null || title.isBlank() ? "Trò chuyện riêng" : title;
        }
    }

    public record ChatKeyContext(UUID conversationId, UUID keyId, String type,
            String publicSalt, List<RemoteDevice> accounts, RemoteDevice senderDevice,
            MessageCrypto.KeyEnvelope recipientEnvelope, String serialized) {}

    public record ChatWriteState(UUID keyId, String type) {}

    public record GroupKeyTransfer(UUID conversationId, UUID keyId,
            MessageCrypto.KeyEnvelope envelope) {}

    public static final class GroupKeyForSync {
        public final UUID conversationId;

        public final UUID keyId;

        public GroupKeyForSync(UUID conversationId, UUID keyId) {
            this.conversationId = conversationId;

            this.keyId = keyId;
        }
    }

    public static final class PendingDeviceSync {
        public final UUID deviceId;
        public final UUID requestId;
        public final int keyVersion;
        public final String label;
        public final String fingerprint;
        public final String agreementPublicKey;
        public final String signingPublicKey;
        public final String publicKeySignature;
        public final String locationCity;
        public final String locationCountry;
        public final Instant lastActiveAt;
        public final Instant requestedAt;

        public PendingDeviceSync(UUID deviceId, UUID requestId, int keyVersion, String label, String fingerprint,
                String agreementPublicKey, String signingPublicKey, String publicKeySignature,
                String locationCity, String locationCountry, Instant lastActiveAt, Instant requestedAt) {
            this.deviceId = deviceId;
            this.requestId = requestId;
            this.keyVersion = keyVersion;
            this.label = label;
            this.fingerprint = fingerprint;
            this.agreementPublicKey = agreementPublicKey;
            this.signingPublicKey = signingPublicKey;
            this.publicKeySignature = publicKeySignature;
            this.locationCity = locationCity;
            this.locationCountry = locationCountry;
            this.lastActiveAt = lastActiveAt;
            this.requestedAt = requestedAt;
        }

        public MessageCrypto.RecipientDevice toRecipientDevice() {
            return new MessageCrypto.RecipientDevice(deviceId,
                    com.chatapp.android.crypto.Base64Url.decode(agreementPublicKey));
        }
    }

    public static final class DeviceSwitchStatus {
        public final String status;
        public final UUID userId;
        public final UUID deviceId;
        public final UUID requestId;
        public final RemoteDevice sourceDevice;
        public final String accountPublicKey;
        public final int accountKeyVersion;
        public final boolean accountKeyConfirmed;
        public final boolean sourceApproved;

        public DeviceSwitchStatus(String status, UUID userId, UUID deviceId, UUID requestId,
                RemoteDevice sourceDevice, String accountPublicKey, int accountKeyVersion,
                boolean accountKeyConfirmed, boolean sourceApproved) {
            this.status = status;
            this.userId = userId;
            this.deviceId = deviceId;
            this.requestId = requestId;
            this.sourceDevice = sourceDevice;
            this.accountPublicKey = accountPublicKey;
            this.accountKeyVersion = accountKeyVersion;
            this.accountKeyConfirmed = accountKeyConfirmed;
            this.sourceApproved = sourceApproved;
        }
    }

    public static final class ConversationHistoryExpectation {
        public final UUID conversationId;
        public final int messageCount;
        public final long lastSequence;

        public ConversationHistoryExpectation(UUID conversationId, int messageCount, long lastSequence) {
            this.conversationId = conversationId;
            this.messageCount = messageCount;
            this.lastSequence = lastSequence;
        }
    }

    public static final class DownloadedConversationHistory {
        public final UUID conversationId;
        public final int downloadedMessageCount;
        public final long lastSequence;
        public final boolean historyComplete;

        public DownloadedConversationHistory(UUID conversationId, int downloadedMessageCount,
                long lastSequence, boolean historyComplete) {
            this.conversationId = conversationId;
            this.downloadedMessageCount = downloadedMessageCount;
            this.lastSequence = lastSequence;
            this.historyComplete = historyComplete;
        }
    }

    public static final class DeviceSwitchManifest {
        public final int totalConversationKeys;
        public final int totalMessages;
        public final List<ConversationHistoryExpectation> conversations;

        public DeviceSwitchManifest(int totalConversationKeys, int totalMessages,
                List<ConversationHistoryExpectation> conversations) {
            this.totalConversationKeys = totalConversationKeys;
            this.totalMessages = totalMessages;
            this.conversations = List.copyOf(conversations);
        }
    }

    public static final class RemoteDevice {
        public final UUID deviceId;
        public final UUID userId;
        public final int keyVersion;
        public final String fingerprint;
        public final String agreementPublicKey;
        public final String signingPublicKey;
        public final String publicKeySignature;
        public final String accountPublicKey;
        public final int accountKeyVersion;
        public final String accountKeySignature;
        public final String accountKeySigningPublicKey;
        public final UUID accountKeySignerDeviceId;
        public final RemoteDevice accountKeySignerDevice;

        public RemoteDevice(
                UUID deviceId,
                UUID userId,
                int keyVersion,
                String fingerprint,
                String agreementPublicKey,
                String signingPublicKey,
                String publicKeySignature) {
            this(deviceId, userId, keyVersion, fingerprint, agreementPublicKey, signingPublicKey,
                    publicKeySignature, null, 0, null, null, null, null);
        }

        public RemoteDevice(
                UUID deviceId,
                UUID userId,
                int keyVersion,
                String fingerprint,
                String agreementPublicKey,
                String signingPublicKey,
                String publicKeySignature,
                String accountPublicKey,
                int accountKeyVersion,
                String accountKeySignature,
                String accountKeySigningPublicKey,
                UUID accountKeySignerDeviceId,
                RemoteDevice accountKeySignerDevice) {
            this.deviceId = deviceId;
            this.userId = userId;
            this.keyVersion = keyVersion;
            this.fingerprint = fingerprint;
            this.agreementPublicKey = agreementPublicKey;
            this.signingPublicKey = signingPublicKey;
            this.publicKeySignature = publicKeySignature;
            this.accountPublicKey = accountPublicKey;
            this.accountKeyVersion = accountKeyVersion;
            this.accountKeySignature = accountKeySignature;
            this.accountKeySigningPublicKey = accountKeySigningPublicKey;
            this.accountKeySignerDeviceId = accountKeySignerDeviceId;
            this.accountKeySignerDevice = accountKeySignerDevice;
        }

        public MessageCrypto.RecipientDevice toRecipientDevice() {
            return new MessageCrypto.RecipientDevice(
                    deviceId, com.chatapp.android.crypto.Base64Url.decode(agreementPublicKey));
        }
    }

    public static final class WireMessage {
        public final UUID id;
        public final UUID clientMessageId;
        public final UUID senderDeviceId;
        public final UUID senderUserId;

        public final long sequenceNumber;
        public final UUID keyId;
        public final String packetKind;
        public final String nonce;
        public final String ciphertext;
        public final String createdAt;
        public final List<UUID> attachmentIds;
        public final String contextNonce;
        public final String contextCiphertext;
        public final String recalledAt;
        public final CallHistory callHistory;

        public WireMessage(
                UUID id,
                UUID clientMessageId,
                UUID senderDeviceId,
                UUID senderUserId,

                long sequenceNumber,
                UUID keyId,
                String packetKind,
                String nonce,
                String ciphertext,
                String createdAt,
                List<UUID> attachmentIds) {
            this(id, clientMessageId, senderDeviceId, senderUserId, sequenceNumber, keyId, packetKind, nonce,
                    ciphertext, createdAt, attachmentIds, null, null);
        }

        public WireMessage(UUID id, UUID clientMessageId, UUID senderDeviceId, UUID senderUserId,
                long sequenceNumber, UUID keyId, String packetKind, String nonce, String ciphertext,
                String createdAt, List<UUID> attachmentIds, String contextNonce, String contextCiphertext) {
            this(id, clientMessageId, senderDeviceId, senderUserId, sequenceNumber, keyId, packetKind, nonce,
                    ciphertext, createdAt, attachmentIds, contextNonce, contextCiphertext, null);
        }

        public WireMessage(UUID id, UUID clientMessageId, UUID senderDeviceId, UUID senderUserId,
                long sequenceNumber, UUID keyId, String packetKind, String nonce, String ciphertext,
                String createdAt, List<UUID> attachmentIds, String contextNonce, String contextCiphertext,
                String recalledAt) {
            this(id, clientMessageId, senderDeviceId, senderUserId, sequenceNumber, keyId, packetKind, nonce,
                    ciphertext, createdAt, attachmentIds, contextNonce, contextCiphertext, recalledAt, null);
        }

        private WireMessage(UUID id, UUID clientMessageId, UUID senderDeviceId, UUID senderUserId,
                long sequenceNumber, UUID keyId, String packetKind, String nonce, String ciphertext,
                String createdAt, List<UUID> attachmentIds, String contextNonce, String contextCiphertext,
                String recalledAt, CallHistory callHistory) {
            this.id = id;
            this.clientMessageId = clientMessageId;
            this.senderDeviceId = senderDeviceId;
            this.senderUserId = senderUserId;

            this.sequenceNumber = sequenceNumber;
            this.keyId = keyId;
            this.packetKind = packetKind;
            this.nonce = nonce;
            this.ciphertext = ciphertext;
            this.createdAt = createdAt;
            this.attachmentIds = List.copyOf(attachmentIds);
            this.contextNonce = contextNonce;
            this.contextCiphertext = contextCiphertext;
            this.recalledAt = recalledAt;
            this.callHistory = callHistory;
        }

        public static WireMessage fromCallHistory(UUID id, UUID senderDeviceId, UUID senderUserId,
                long sequenceNumber, String createdAt, CallHistory history) {
            return new WireMessage(id, id, senderDeviceId, senderUserId, sequenceNumber, null, "CALL_HISTORY", "", "",
                    createdAt, List.of(), null, null, null, history);
        }

        public boolean isRecalled() { return recalledAt != null; }

        public WireMessage recalled(String at) {
            return new WireMessage(id, clientMessageId, senderDeviceId, senderUserId, sequenceNumber, keyId,
                    packetKind, nonce, "", createdAt, List.of(), null, null, at);
        }
    }

    public record MessageRecall(UUID messageId, String recalledAt, long sequence) {}

    public record MessageReaction(UUID messageId, UUID userId, UUID senderDeviceId, UUID clientMessageId,
            UUID keyId, String nonce, String ciphertext, long revision, boolean additive) {}

    public record MessageReactionPage(List<MessageReaction> reactions, long nextAfter) {}

    public enum CallMedia { AUDIO, VIDEO }

    public enum CallState { RINGING, ACTIVE, DECLINED, ENDED, EXPIRED }

    public enum CallOutcome { COMPLETED, CANCELLED, DECLINED, MISSED, FAILED, BUSY }

    public record CallHistory(CallMedia media, CallOutcome outcome, int durationSeconds) { }

    public record DirectCall(UUID id, UUID conversationId, UUID keyId, UUID callerUserId, UUID calleeUserId,
            UUID callerDeviceId, UUID calleeDeviceId, String callerName, CallMedia media, CallState state,
            String offer, String answer, boolean recipientBusy, long expiresAtEpochMillis) {
        public boolean isRingingFor(Session session) {
            return state == CallState.RINGING && calleeUserId.equals(session.userId())
                    && calleeDeviceId.equals(session.deviceId());
        }
    }

    public record CallIceServer(List<String> urls, String username, String credential) {}

    /** Metadata for a push that FCM accepted but this device has not acknowledged as processed. */
    public static final class PushDelivery {
        public final UUID messageId;
        public final UUID conversationId;
        public final long sequenceNumber;
        public final String conversationType;
        public final String title;
        public final String groupAvatarId;
        public final UUID senderUserId;
        public final String senderName;
        public final String packetKind;

        public PushDelivery(
                UUID messageId,
                UUID conversationId,
                long sequenceNumber,
                String conversationType,
                String title,
                String groupAvatarId,
                UUID senderUserId,
                String senderName,
                String packetKind) {
            this.messageId = messageId;
            this.conversationId = conversationId;
            this.sequenceNumber = sequenceNumber;
            this.conversationType = conversationType;
            this.title = title;
            this.groupAvatarId = groupAvatarId;
            this.senderUserId = senderUserId;
            this.senderName = senderName;
            this.packetKind = packetKind;
        }
    }

    public record VideoPoster(String jpeg, long durationMs) { }

    public record AttachmentReference(UUID attachmentId, UUID keyId, UUID senderDeviceId,
            String name, String mimeType, long originalSize, int chunkCount, String ciphertextSha256,
            List<String> chunkSha256, VideoPoster videoPoster) {
        public AttachmentReference(UUID attachmentId, UUID keyId, UUID senderDeviceId,
                String name, String mimeType, long originalSize, int chunkCount, String ciphertextSha256) {
            this(attachmentId, keyId, senderDeviceId, name, mimeType, originalSize, chunkCount, ciphertextSha256, List.of());
        }

        public AttachmentReference(UUID attachmentId, UUID keyId, UUID senderDeviceId,
                String name, String mimeType, long originalSize, int chunkCount, String ciphertextSha256,
                List<String> chunkSha256) {
            this(attachmentId, keyId, senderDeviceId, name, mimeType, originalSize, chunkCount,
                    ciphertextSha256, chunkSha256, null);
        }

        public AttachmentReference {
            chunkSha256 = List.copyOf(chunkSha256);
        }

        public AttachmentReference withChunkSha256(List<String> hashes) {
            return new AttachmentReference(attachmentId, keyId, senderDeviceId, name, mimeType,
                    originalSize, chunkCount, ciphertextSha256, hashes, videoPoster);
        }
    }

    public static final class AttachmentManifest {
        public final UUID id;
        public final UUID conversationId;
        public final UUID uploaderDeviceId;

        public final UUID keyId;
        public final long expectedSize;
        public final int expectedChunkCount;
        public final String ciphertextSha256;

        public AttachmentManifest(
                UUID id,
                UUID conversationId,
                UUID uploaderDeviceId,

                UUID keyId,
                long expectedSize,
                int expectedChunkCount,
                String ciphertextSha256) {
            this.id = id;
            this.conversationId = conversationId;
            this.uploaderDeviceId = uploaderDeviceId;

            this.keyId = keyId;
            this.expectedSize = expectedSize;
            this.expectedChunkCount = expectedChunkCount;
            this.ciphertextSha256 = ciphertextSha256;
        }
    }
}
