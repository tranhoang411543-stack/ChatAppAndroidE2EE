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

    public static final class Conversation {
        public final UUID id;
        public final String type;
        public final String title;
        public final String groupAvatarId;
        public final UUID ownerUserId;
        public final long membershipVersion;
        public final String status;
        public final boolean keyReady;
        public final boolean keySetupRequired;
        public final List<UUID> memberUserIds;
        public final Map<UUID, String> memberDisplayNames;
        public final long latestSequence;
        public final WireMessage latestMessage;

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                long membershipVersion,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                WireMessage latestMessage) {
            this(id, type, title, ownerUserId, membershipVersion, status, keyReady, keySetupRequired,
                    memberUserIds, memberDisplayNames,
                    latestMessage == null ? 0 : latestMessage.sequenceNumber, latestMessage, null);
        }

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                long membershipVersion,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                long latestSequence,
                WireMessage latestMessage) {
            this(id, type, title, ownerUserId, membershipVersion, status, keyReady, keySetupRequired,
                    memberUserIds, memberDisplayNames, latestSequence, latestMessage, null);
        }

        public Conversation(
                UUID id,
                String type,
                String title,
                UUID ownerUserId,
                long membershipVersion,
                String status,
                boolean keyReady,
                boolean keySetupRequired,
                List<UUID> memberUserIds,
                Map<UUID, String> memberDisplayNames,
                long latestSequence,
                WireMessage latestMessage,
                String groupAvatarId) {
            this.id = id;
            this.type = type;
            this.title = title;
            this.groupAvatarId = "GROUP".equals(type) ? GroupAvatarCatalog.normalizeId(groupAvatarId) : null;
            this.ownerUserId = ownerUserId;
            this.membershipVersion = membershipVersion;
            this.status = status;
            this.keyReady = keyReady;
            this.keySetupRequired = keySetupRequired;
            this.memberUserIds = List.copyOf(memberUserIds);
            this.memberDisplayNames = Map.copyOf(memberDisplayNames);
            this.latestSequence = latestSequence;
            this.latestMessage = latestMessage;
        }

        public String displayName() {
            return title == null || title.isBlank() ? "Trò chuyện riêng" : title;
        }
    }

    public static final class ConversationKeyEnvelope {
        public final UUID conversationId;
        public final long membershipVersion;
        public final UUID epochId;
        public final UUID senderDeviceId;
        public final MessageCrypto.KeyEnvelope envelope;
        public final int envelopeScheme;
        public final RemoteDevice senderDevice;

        public ConversationKeyEnvelope(UUID conversationId, long membershipVersion, UUID epochId,
                UUID senderDeviceId, MessageCrypto.KeyEnvelope envelope) {
            this(conversationId, membershipVersion, epochId, senderDeviceId, envelope, 1, null);
        }

        public ConversationKeyEnvelope(UUID conversationId, long membershipVersion, UUID epochId,
                UUID senderDeviceId, MessageCrypto.KeyEnvelope envelope, int envelopeScheme, RemoteDevice senderDevice) {
            this.conversationId = conversationId;
            this.membershipVersion = membershipVersion;
            this.epochId = epochId;
            this.senderDeviceId = senderDeviceId;
            this.envelope = envelope;
            this.envelopeScheme = envelopeScheme;
            this.senderDevice = senderDevice;
        }
    }

    public static final class ConversationKeyVersion {
        public final UUID conversationId;
        public final long membershipVersion;
        public final UUID epochId;

        public ConversationKeyVersion(UUID conversationId, long membershipVersion, UUID epochId) {
            this.conversationId = conversationId;
            this.membershipVersion = membershipVersion;
            this.epochId = epochId;
        }
    }

    public static final class LegacyMessageKey {
        public final UUID messageId;
        public final UUID conversationId;
        public final UUID clientMessageId;
        public final UUID senderDeviceId;
        public final long membershipVersion;
        public final String packetKind;
        public final MessageCrypto.KeyEnvelope sourceEnvelope;

        public LegacyMessageKey(UUID messageId, UUID conversationId, UUID clientMessageId,
                UUID senderDeviceId, long membershipVersion, String packetKind,
                MessageCrypto.KeyEnvelope sourceEnvelope) {
            this.messageId = messageId;
            this.conversationId = conversationId;
            this.clientMessageId = clientMessageId;
            this.senderDeviceId = senderDeviceId;
            this.membershipVersion = membershipVersion;
            this.packetKind = packetKind;
            this.sourceEnvelope = sourceEnvelope;
        }
    }

    public static final class LegacyAttachmentKey {
        public final UUID attachmentId;
        public final UUID conversationId;
        public final UUID uploaderDeviceId;
        public final long membershipVersion;
        public final MessageCrypto.KeyEnvelope sourceEnvelope;

        public LegacyAttachmentKey(UUID attachmentId, UUID conversationId, UUID uploaderDeviceId,
                long membershipVersion, MessageCrypto.KeyEnvelope sourceEnvelope) {
            this.attachmentId = attachmentId;
            this.conversationId = conversationId;
            this.uploaderDeviceId = uploaderDeviceId;
            this.membershipVersion = membershipVersion;
            this.sourceEnvelope = sourceEnvelope;
        }
    }

    public static final class WrappedLegacyKey {
        public final UUID contentId;
        public final MessageCrypto.KeyEnvelope envelope;

        public WrappedLegacyKey(UUID contentId, MessageCrypto.KeyEnvelope envelope) {
            this.contentId = contentId;
            this.envelope = envelope;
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
        public final int totalLegacyMessageKeys;
        public final int totalLegacyAttachmentKeys;
        public final int totalMessages;
        public final List<ConversationHistoryExpectation> conversations;

        public DeviceSwitchManifest(int totalConversationKeys, int totalLegacyMessageKeys,
                int totalLegacyAttachmentKeys, int totalMessages,
                List<ConversationHistoryExpectation> conversations) {
            this.totalConversationKeys = totalConversationKeys;
            this.totalLegacyMessageKeys = totalLegacyMessageKeys;
            this.totalLegacyAttachmentKeys = totalLegacyAttachmentKeys;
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
        public final long membershipVersion;
        public final long sequenceNumber;
        public final short protocolVersion;
        public final String packetKind;
        public final String nonce;
        public final String ciphertext;
        public final String createdAt;
        public final MessageCrypto.KeyEnvelope ownEnvelope;
        public final List<UUID> attachmentIds;

        public WireMessage(
                UUID id,
                UUID clientMessageId,
                UUID senderDeviceId,
                UUID senderUserId,
                long membershipVersion,
                long sequenceNumber,
                short protocolVersion,
                String packetKind,
                String nonce,
                String ciphertext,
                String createdAt,
                MessageCrypto.KeyEnvelope ownEnvelope,
                List<UUID> attachmentIds) {
            this.id = id;
            this.clientMessageId = clientMessageId;
            this.senderDeviceId = senderDeviceId;
            this.senderUserId = senderUserId;
            this.membershipVersion = membershipVersion;
            this.sequenceNumber = sequenceNumber;
            this.protocolVersion = protocolVersion;
            this.packetKind = packetKind;
            this.nonce = nonce;
            this.ciphertext = ciphertext;
            this.createdAt = createdAt;
            this.ownEnvelope = ownEnvelope;
            this.attachmentIds = List.copyOf(attachmentIds);
        }
    }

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

    public static final class AttachmentManifest {
        public final UUID id;
        public final UUID conversationId;
        public final UUID uploaderDeviceId;
        public final long membershipVersion;
        public final short protocolVersion;
        public final long expectedSize;
        public final int expectedChunkCount;
        public final String ciphertextSha256;
        public final MessageCrypto.KeyEnvelope ownEnvelope;

        public AttachmentManifest(
                UUID id,
                UUID conversationId,
                UUID uploaderDeviceId,
                long membershipVersion,
                short protocolVersion,
                long expectedSize,
                int expectedChunkCount,
                String ciphertextSha256,
                MessageCrypto.KeyEnvelope ownEnvelope) {
            this.id = id;
            this.conversationId = conversationId;
            this.uploaderDeviceId = uploaderDeviceId;
            this.membershipVersion = membershipVersion;
            this.protocolVersion = protocolVersion;
            this.expectedSize = expectedSize;
            this.expectedChunkCount = expectedChunkCount;
            this.ciphertextSha256 = ciphertextSha256;
            this.ownEnvelope = ownEnvelope;
        }
    }
}
