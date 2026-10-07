package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.Entity;

/** Separates the forward delta cursor from the backward history boundary. */
@Entity(
        tableName = "conversation_sync_state",
        primaryKeys = {"accountId", "conversationId"})
public final class ConversationSyncStateEntity {
    @NonNull public String accountId = "";
    @NonNull public String conversationId = "";
    public long lastSyncedSequence;
    public long oldestCachedSequence;
    public boolean historyComplete;
    public String lastSuccessfulSyncAt;

    public ConversationSyncStateEntity() {
    }

    public ConversationSyncStateEntity(String accountId, String conversationId) {
        this.accountId = accountId;
        this.conversationId = conversationId;
    }
}
