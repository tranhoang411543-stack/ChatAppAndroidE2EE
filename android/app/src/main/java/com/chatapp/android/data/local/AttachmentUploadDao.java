package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;

import java.util.List;

@Dao
public interface AttachmentUploadDao {
    @Insert void insert(AttachmentUploadEntity row);

    @Query("SELECT * FROM attachment_uploads WHERE accountId=:account AND conversationId=:conversation ORDER BY createdAt")
    LiveData<List<AttachmentUploadEntity>> observeConversation(String account, String conversation);

    @Query("DELETE FROM attachment_uploads WHERE accountId=:account AND clientMessageId IN (:messageIds) " +
            "AND EXISTS (SELECT 1 FROM messages WHERE messages.accountId=attachment_uploads.accountId " +
            "AND messages.conversationId=attachment_uploads.conversationId AND messages.senderDeviceId=attachment_uploads.senderDeviceId " +
            "AND messages.clientMessageId=attachment_uploads.clientMessageId)")
    void deleteAcknowledged(String account, List<String> messageIds);

    @Query("DELETE FROM attachment_uploads WHERE accountId=:account AND clientMessageId=:messageId")
    void delete(String account, String messageId);

    @Query("DELETE FROM attachment_uploads WHERE accountId=:account")
    void deleteAllForAccount(String account);
}
