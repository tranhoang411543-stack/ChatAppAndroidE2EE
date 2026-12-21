package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.Index;

/** Local receipt for an unfinished attachment. The source, preview and keys stay in memory. */
@Entity(tableName = "attachment_uploads", primaryKeys = {"accountId", "clientMessageId"},
        indices = @Index(value = {"accountId", "conversationId", "createdAt"}))
public final class AttachmentUploadEntity {
    @NonNull public String accountId = "";
    @NonNull public String conversationId = "";
    @NonNull public String clientMessageId = "";
    @NonNull public String attachmentId = "";
    @NonNull public String senderDeviceId = "";
    @NonNull public String createdAt = "";
}
