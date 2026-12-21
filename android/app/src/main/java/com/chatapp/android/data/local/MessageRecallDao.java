package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Upsert;

import java.util.List;

@Dao
public interface MessageRecallDao {
    @Query("SELECT * FROM message_recalls WHERE accountId=:account AND conversationId=:conversation")
    LiveData<List<MessageRecallEntity>> observe(String account, String conversation);

    @Query("SELECT COALESCE(MAX(sequence), 0) FROM message_recalls WHERE accountId=:account AND conversationId=:conversation")
    long cursor(String account, String conversation);

    @Query("SELECT * FROM message_recalls WHERE accountId=:account AND messageId IN (:ids)")
    List<MessageRecallEntity> find(String account, List<String> ids);

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    void insertKnown(List<MessageRecallEntity> recalls);

    @Upsert
    void upsertPage(List<MessageRecallEntity> recalls);

    @Query("DELETE FROM message_recalls WHERE accountId=:account")
    void deleteForAccount(String account);
}
