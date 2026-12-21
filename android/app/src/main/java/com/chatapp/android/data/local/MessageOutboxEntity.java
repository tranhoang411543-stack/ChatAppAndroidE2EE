package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Index;

import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;

import java.util.List;
import java.util.UUID;

/** Durable encrypted text-message packet waiting for an authoritative server acknowledgement. */
@Entity(
        tableName = "message_outbox",
        primaryKeys = {"accountId", "clientMessageId"},
        indices = {@Index(value = {"accountId", "conversationId", "createdAt"})})
public final class MessageOutboxEntity {
    public static final String PENDING = "PENDING";
    public static final String SENDING = "SENDING";
    public static final String FAILED = "FAILED";
    public static final String WAITING_FOR_KEY_REFRESH = "WAITING_FOR_KEY_REFRESH";

    @NonNull public String accountId = "";
    @NonNull public String clientMessageId = "";
    @NonNull public String conversationId = "";
    @NonNull public String senderDeviceId = "";
    @NonNull public String senderUserId = "";

    @NonNull public String keyId = "";
    @NonNull public String packetKind = "TEXT";
    @NonNull public String nonce = "";
    @NonNull public String ciphertext = "";
    public String contextNonce;
    public String contextCiphertext;
    @NonNull public String createdAt = "";
    @NonNull public String state = PENDING;
    public String failureCode;
    @ColumnInfo(defaultValue = "0") public int attemptCount;
    @ColumnInfo(defaultValue = "0") public long lastAttemptAtEpochMillis;
    @ColumnInfo(defaultValue = "0") public long nextRetryAtEpochMillis;

    public MessageOutboxEntity() {
    }

    public static MessageOutboxEntity fromPacket(String accountId, UUID conversationId,
            UUID senderDeviceId, UUID senderUserId, MessageCrypto.EncryptedPacket packet, String createdAt) {
        if (packet == null || packet.keyId() == null || !"TEXT".equals(packet.packetKind())) {
            throw new IllegalArgumentException("Only encrypted text messages can enter the outbox.");
        }
        String scopedAccount = required(accountId, "accountId");
        if (senderUserId == null || !scopedAccount.equals(senderUserId.toString())) {
            throw new IllegalArgumentException("senderUserId must match the outbox account.");
        }
        MessageOutboxEntity row = new MessageOutboxEntity();
        row.accountId = scopedAccount;
        row.clientMessageId = packet.clientMessageId().toString();
        row.conversationId = requiredId(conversationId, "conversationId");
        row.senderDeviceId = requiredId(senderDeviceId, "senderDeviceId");
        row.senderUserId = requiredId(senderUserId, "senderUserId");

        row.keyId = packet.keyId().toString();
        row.packetKind = packet.packetKind();
        row.nonce = required(packet.nonce(), "nonce");
        row.ciphertext = required(packet.ciphertext(), "ciphertext");
        row.contextNonce = packet.contextNonce();
        row.contextCiphertext = packet.contextCiphertext();
        row.createdAt = required(createdAt, "createdAt");
        return row;
    }

    public MessageCrypto.EncryptedPacket toPacket() {
        return new MessageCrypto.EncryptedPacket(
                UUID.fromString(clientMessageId), UUID.fromString(keyId),
                packetKind, nonce, ciphertext, contextNonce, contextCiphertext);
    }

    /** Creates an in-memory-only timeline item. It is never inserted into the server-message table. */
    public Models.WireMessage toPendingWireMessage() {
        UUID id = UUID.fromString(clientMessageId);
        return new Models.WireMessage(
                id, id, UUID.fromString(senderDeviceId), UUID.fromString(senderUserId),
                0, UUID.fromString(keyId), packetKind, nonce, ciphertext,
                createdAt, List.of(), contextNonce, contextCiphertext);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }

    private static String requiredId(UUID value, String field) {
        if (value == null) throw new IllegalArgumentException(field + " is required.");
        return value.toString();
    }
}
