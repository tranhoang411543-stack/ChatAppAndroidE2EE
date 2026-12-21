package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Query;
import androidx.room.Upsert;

import java.util.List;

@Dao
public interface ConversationDao {
    @Query("SELECT * FROM conversations WHERE accountId = :accountId ORDER BY latestActivityAt DESC, conversationId ASC")
    LiveData<List<ConversationEntity>> observeForAccount(String accountId);

    /** Synchronous query: call from a repository worker/executor, never from the UI thread. */
    @Query("SELECT * FROM conversations WHERE accountId = :accountId ORDER BY latestActivityAt DESC, conversationId ASC")
    List<ConversationEntity> getForAccount(String accountId);

    @Query("SELECT * FROM conversations WHERE accountId = :accountId AND conversationId = :conversationId LIMIT 1")
    ConversationEntity get(String accountId, String conversationId);

    @Query("UPDATE conversations SET latestSequence = CASE WHEN latestSequence < :sequenceNumber THEN :sequenceNumber ELSE latestSequence END, latestActivityAt = CASE WHEN latestSequence < :sequenceNumber THEN :createdAt ELSE latestActivityAt END WHERE accountId = :accountId AND conversationId = :conversationId")
    void advanceLatestMessage(String accountId, String conversationId, long sequenceNumber, String createdAt);

    @Query("UPDATE conversations SET pendingReadThroughSequence = :sequence, " +
            "unreadCount = CASE WHEN latestSequence <= :sequence THEN 0 ELSE unreadCount END " +
            "WHERE accountId = :accountId AND conversationId = :conversationId " +
            "AND :sequence > MAX(readThroughSequence, COALESCE(clearedThroughSequence, 0), pendingReadThroughSequence)")
    int queueRead(String accountId, String conversationId, long sequence);

    @Query("SELECT * FROM conversations WHERE accountId = :accountId " +
            "AND pendingReadThroughSequence > MAX(readThroughSequence, COALESCE(clearedThroughSequence, 0))")
    List<ConversationEntity> pendingReads(String accountId);

    @Upsert
    void upsertAll(List<ConversationEntity> conversations);

    @Query("DELETE FROM conversations WHERE accountId = :accountId")
    void deleteAllForAccount(String accountId);

    @Query("DELETE FROM conversations WHERE accountId = :accountId AND conversationId NOT IN (:conversationIds)")
    void deleteMissingFromSnapshot(String accountId, List<String> conversationIds);
}
