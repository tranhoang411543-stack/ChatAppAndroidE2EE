package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Query;
import androidx.room.Upsert;

import java.util.List;

@Dao
public interface ConversationSyncStateDao {
    @Query("SELECT * FROM conversation_sync_state WHERE accountId = :accountId AND conversationId = :conversationId LIMIT 1")
    LiveData<ConversationSyncStateEntity> observe(String accountId, String conversationId);

    /** Synchronous query: call from a repository worker/executor, never from the UI thread. */
    @Query("SELECT * FROM conversation_sync_state WHERE accountId = :accountId AND conversationId = :conversationId LIMIT 1")
    ConversationSyncStateEntity get(String accountId, String conversationId);

    @Upsert
    void upsert(ConversationSyncStateEntity state);

    @Query("DELETE FROM conversation_sync_state WHERE accountId = :accountId")
    void deleteAllForAccount(String accountId);

    @Query("DELETE FROM conversation_sync_state WHERE accountId = :accountId AND conversationId NOT IN (:conversationIds)")
    void deleteForConversationsMissingFromSnapshot(String accountId, List<String> conversationIds);
}
