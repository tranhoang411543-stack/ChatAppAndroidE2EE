package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.Index;

import com.chatapp.android.model.Models;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Cached encrypted packets and call results. Never store message plaintext or key material here. */
@Entity(
        tableName = "messages",
        primaryKeys = {"accountId", "messageId"},
        indices = {
                @Index(value = {"accountId", "conversationId", "sequenceNumber"}, unique = true),
                @Index(value = {"accountId", "senderDeviceId", "clientMessageId"}, unique = true),
                @Index(value = {"accountId", "conversationId", "createdAt"})
        })
public final class MessageEntity {
    @NonNull public String accountId = "";
    @NonNull public String messageId = "";
    @NonNull public String conversationId = "";
    @NonNull public String clientMessageId = "";
    @NonNull public String senderDeviceId = "";
    @NonNull public String senderUserId = "";

    public long sequenceNumber;
    @NonNull public String keyId = "";
    @NonNull public String packetKind = "";
    @NonNull public String nonce = "";
    @NonNull public String ciphertext = "";
    public String contextNonce;
    public String contextCiphertext;
    public String recalledAt;
    public String callMedia;
    public String callOutcome;
    public Integer callDurationSeconds;
    @NonNull public String createdAt = "";
    @NonNull public String attachmentIdsJson = "[]";

    public MessageEntity() {
    }

    public static MessageEntity fromWireMessage(
            String accountId, String conversationId, Models.WireMessage wireMessage) {
        if (wireMessage == null || wireMessage.id == null || wireMessage.clientMessageId == null
                || wireMessage.senderDeviceId == null || wireMessage.senderUserId == null) {
            throw new IllegalArgumentException("Wire message identity fields are required.");
        }
        MessageEntity entity = new MessageEntity();
        entity.accountId = required(accountId, "accountId");
        entity.messageId = wireMessage.id.toString();
        entity.conversationId = required(conversationId, "conversationId");
        entity.clientMessageId = wireMessage.callHistory == null
                ? wireMessage.clientMessageId.toString() : "call:" + entity.messageId;
        entity.senderDeviceId = wireMessage.senderDeviceId.toString();
        entity.senderUserId = wireMessage.senderUserId.toString();

        entity.sequenceNumber = wireMessage.sequenceNumber;
        if (entity.sequenceNumber < 1) throw new IllegalArgumentException("Server sequence must be positive.");
        entity.createdAt = required(wireMessage.createdAt, "createdAt");
        entity.packetKind = required(wireMessage.packetKind, "packetKind");
        if (wireMessage.callHistory != null) {
            entity.callMedia = wireMessage.callHistory.media().name();
            entity.callOutcome = wireMessage.callHistory.outcome().name();
            entity.callDurationSeconds = wireMessage.callHistory.durationSeconds();
            return entity;
        }
        entity.keyId = wireMessage.keyId.toString();
        entity.nonce = required(wireMessage.nonce, "nonce");
        entity.ciphertext = wireMessage.isRecalled() ? "" : required(wireMessage.ciphertext, "ciphertext");
        entity.contextNonce = wireMessage.contextNonce;
        entity.contextCiphertext = wireMessage.contextCiphertext;
        entity.attachmentIdsJson = encodeAttachmentIds(wireMessage.attachmentIds);
        if (wireMessage.isRecalled()) entity.applyRecall(wireMessage.recalledAt);
        return entity;
    }

    public Models.WireMessage toWireMessage() {
        if (callMedia != null) {
            return Models.WireMessage.fromCallHistory(UUID.fromString(messageId), UUID.fromString(senderDeviceId),
                    UUID.fromString(senderUserId), sequenceNumber, createdAt,
                    new Models.CallHistory(Models.CallMedia.valueOf(callMedia), Models.CallOutcome.valueOf(callOutcome),
                            callDurationSeconds == null ? 0 : callDurationSeconds));
        }
        return new Models.WireMessage(
                UUID.fromString(messageId),
                UUID.fromString(clientMessageId),
                UUID.fromString(senderDeviceId),
                UUID.fromString(senderUserId),

                sequenceNumber,
                UUID.fromString(keyId),
                packetKind,
                nonce,
                ciphertext,
                createdAt,
                decodeAttachmentIds(attachmentIdsJson), contextNonce, contextCiphertext, recalledAt);
    }

    void applyRecall(String timestamp) {
        recalledAt = timestamp;
        ciphertext = "";
        contextNonce = null;
        contextCiphertext = null;
        attachmentIdsJson = "[]";
    }

    private static String encodeAttachmentIds(List<UUID> attachmentIds) {
        JSONArray array = new JSONArray();
        if (attachmentIds != null) {
            for (UUID attachmentId : attachmentIds) if (attachmentId != null) array.put(attachmentId.toString());
        }
        return array.toString();
    }

    private static List<UUID> decodeAttachmentIds(String json) {
        ArrayList<UUID> ids = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < array.length(); i++) ids.add(UUID.fromString(array.getString(i)));
            return ids;
        } catch (JSONException | IllegalArgumentException exception) {
            throw new IllegalStateException("Cached attachment ID metadata is invalid.", exception);
        }
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }
}
