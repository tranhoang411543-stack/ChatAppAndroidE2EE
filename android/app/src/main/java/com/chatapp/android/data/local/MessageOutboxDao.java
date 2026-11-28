package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface MessageOutboxDao {
    @Query("SELECT * FROM message_outbox WHERE accountId = :accountId AND conversationId = :conversationId ORDER BY createdAt ASC, clientMessageId ASC")
    LiveData<List<MessageOutboxEntity>> observeConversation(String accountId, String conversationId);

    @Query("SELECT * FROM message_outbox WHERE accountId = :accountId AND clientMessageId = :clientMessageId LIMIT 1")
    MessageOutboxEntity get(String accountId, String clientMessageId);

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    long insert(MessageOutboxEntity row);

    @Query("UPDATE message_outbox SET state = 'SENDING', failureCode = NULL, attemptCount = attemptCount + 1, lastAttemptAtEpochMillis = :attemptedAt, nextRetryAtEpochMillis = 0 WHERE accountId = :accountId AND clientMessageId = :clientMessageId")
    void markSending(String accountId, String clientMessageId, long attemptedAt);

    @Query("UPDATE message_outbox SET state = :state, failureCode = :failureCode, nextRetryAtEpochMillis = :nextRetryAt WHERE accountId = :accountId AND clientMessageId = :clientMessageId")
    void updateStateAndRetryAt(String accountId, String clientMessageId, String state,
            String failureCode, long nextRetryAt);

    @Query("UPDATE message_outbox SET state = 'PENDING', failureCode = NULL, attemptCount = 0, lastAttemptAtEpochMillis = 0, nextRetryAtEpochMillis = 0 WHERE accountId = :accountId AND clientMessageId = :clientMessageId")
    void resetForManualRetry(String accountId, String clientMessageId);

    @Query("UPDATE message_outbox SET state = 'FAILED', failureCode = 'AUTO_RETRY_DISABLED', nextRetryAtEpochMillis = 0 WHERE accountId = :accountId AND state IN ('PENDING', 'SENDING')")
    void markInterruptedAsFailed(String accountId);

    @Query("DELETE FROM message_outbox WHERE accountId = :accountId AND clientMessageId = :clientMessageId")
    void delete(String accountId, String clientMessageId);

    @Query("DELETE FROM message_outbox WHERE accountId = :accountId")
    void deleteAllForAccount(String accountId);
}
