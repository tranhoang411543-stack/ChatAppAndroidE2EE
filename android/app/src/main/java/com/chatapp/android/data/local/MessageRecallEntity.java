package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.Ignore;
import androidx.room.Index;

import com.chatapp.android.model.Models;

import java.util.UUID;

/** Keeps a recall even when the original message has never been downloaded to this device. */
@Entity(tableName = "message_recalls", primaryKeys = {"accountId", "messageId"},
        indices = @Index(value = {"accountId", "conversationId", "sequence"}))
public final class MessageRecallEntity {
    @NonNull public String accountId = "";
    @NonNull public String conversationId = "";
    @NonNull public String messageId = "";
    @NonNull public String recalledAt = "";
    // A zero sequence marks a recall learned outside of the ordered server feed.
    public long sequence;

    public MessageRecallEntity() {}

    @Ignore
    MessageRecallEntity(String accountId, String conversationId, String messageId, String recalledAt, long sequence) {
        this.accountId = accountId;
        this.conversationId = conversationId;
        this.messageId = messageId;
        this.recalledAt = recalledAt;
        this.sequence = sequence;
    }

    public Models.MessageRecall toModel() {
        return new Models.MessageRecall(UUID.fromString(messageId), recalledAt, sequence);
    }
}
