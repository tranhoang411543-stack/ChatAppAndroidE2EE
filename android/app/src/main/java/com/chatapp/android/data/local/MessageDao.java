package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Query;
import androidx.room.Upsert;

import java.util.List;

@Dao
public interface MessageDao {
    /** Observes all current encrypted conversation previews in one Room query. */
    @Query("SELECT messages.* FROM messages INNER JOIN conversations "
            + "ON conversations.accountId = messages.accountId "
            + "AND conversations.conversationId = messages.conversationId "
            + "AND conversations.latestSequence = messages.sequenceNumber "
            + "WHERE conversations.accountId = :accountId AND conversations.latestSequence > 0")
    LiveData<List<MessageEntity>> observeLatestForAccount(String accountId);

    /** Observes only the newest bounded window, returned in timeline order. */
    @Query("SELECT * FROM messages WHERE accountId = :accountId AND conversationId = :conversationId "
            + "AND sequenceNumber IN (SELECT sequenceNumber FROM messages WHERE accountId = :accountId "
            + "AND conversationId = :conversationId ORDER BY sequenceNumber DESC LIMIT :limit) "
            + "ORDER BY sequenceNumber ASC")
    LiveData<List<MessageEntity>> observeLatest(String accountId, String conversationId, int limit);

    /** Returns one local older page, newest first; reverse it before displaying. */
    @Query("SELECT * FROM messages WHERE accountId = :accountId AND conversationId = :conversationId "
            + "AND sequenceNumber < :beforeSequence ORDER BY sequenceNumber DESC LIMIT :limit")
    List<MessageEntity> getBefore(String accountId, String conversationId, long beforeSequence, int limit);

    @Query("SELECT * FROM messages WHERE accountId = :accountId AND conversationId = :conversationId "
            + "AND sequenceNumber > :afterSequence ORDER BY sequenceNumber ASC LIMIT :limit")
    List<MessageEntity> getAfterPage(String accountId, String conversationId, long afterSequence, int limit);

    /** Returns newest-first so a caller can cheaply read a bounded latest page. */
    @Query("SELECT * FROM messages WHERE accountId = :accountId AND conversationId = :conversationId ORDER BY sequenceNumber DESC LIMIT :limit")
    List<MessageEntity> getLatest(String accountId, String conversationId, int limit);

    @Query("SELECT * FROM messages WHERE accountId = :accountId AND conversationId = :conversationId AND sequenceNumber = :sequenceNumber LIMIT 1")
    MessageEntity getBySequence(String accountId, String conversationId, long sequenceNumber);

    @Query("SELECT * FROM messages WHERE accountId = :accountId AND conversationId = :conversationId AND sequenceNumber = :sequenceNumber LIMIT 1")
    LiveData<MessageEntity> observeBySequence(String accountId, String conversationId, long sequenceNumber);

    @Upsert
    void upsertAll(List<MessageEntity> messages);

    @Query("UPDATE messages SET recalledAt=:at, ciphertext='', contextNonce=NULL, contextCiphertext=NULL, attachmentIdsJson='[]' "
            + "WHERE accountId=:account AND conversationId=:conversation AND messageId=:id AND recalledAt IS NULL")
    void applyRecall(String account, String conversation, String id, String at);

    @Query("DELETE FROM messages WHERE accountId = :accountId")
    void deleteAllForAccount(String accountId);

    @Query("DELETE FROM messages WHERE accountId = :accountId AND conversationId = :conversationId "
            + "AND sequenceNumber <= :throughSequence")
    void deleteThrough(String accountId, String conversationId, long throughSequence);

    @Query("DELETE FROM messages WHERE accountId = :accountId AND conversationId NOT IN (:conversationIds)")
    void deleteForConversationsMissingFromSnapshot(String accountId, List<String> conversationIds);
}
