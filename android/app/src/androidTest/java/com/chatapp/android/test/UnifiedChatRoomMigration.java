package com.chatapp.android.test;

import android.content.Context;
import androidx.room.Room;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;
import com.chatapp.android.data.local.ChatLocalDatabase;
import com.chatapp.android.data.local.ConversationEntity;
import com.chatapp.android.data.local.ConversationSyncStateEntity;
import com.chatapp.android.data.local.MessageEntity;
import java.lang.reflect.Field;
import java.util.List;
import java.util.UUID;

/** Checks Room's schema validation and the scope of the local chat cutover. */
final class UnifiedChatRoomMigration {
    private UnifiedChatRoomMigration() {}

    static void verify(Context app) throws Exception {
        String name = "chat-protocol-test-" + UUID.randomUUID() + ".db";
        String accountId = UUID.randomUUID().toString();
        String conversationId = UUID.randomUUID().toString();
        try {
            ChatLocalDatabase before = Room.databaseBuilder(app, ChatLocalDatabase.class, name).build();
            try {
                ConversationEntity conversation = new ConversationEntity();
                conversation.accountId = accountId;
                conversation.conversationId = conversationId;
                conversation.type = "DIRECT";
                conversation.title = "Saved conversation";
                conversation.latestSequence = 19;
                conversation.keyReady = true;
                before.conversationDao().upsertAll(List.of(conversation));
                ConversationSyncStateEntity state = new ConversationSyncStateEntity(accountId, conversationId);
                state.lastSyncedSequence = 19;
                before.conversationSyncStateDao().upsert(state);
                SupportSQLiteDatabase raw = before.getOpenHelper().getWritableDatabase();
                // The migration replaces these two tables in full. Only their prior data matters.
                raw.execSQL("DROP TABLE messages");
                raw.execSQL("CREATE TABLE messages (membershipVersion INTEGER, ciphertext TEXT)");
                raw.execSQL("INSERT INTO messages VALUES (1, 'old packet')");
                raw.execSQL("DROP TABLE message_outbox");
                raw.execSQL("CREATE TABLE message_outbox (membershipVersion INTEGER, ciphertext TEXT)");
                raw.execSQL("INSERT INTO message_outbox VALUES (1, 'old draft')");
                raw.execSQL("DROP TABLE attachment_uploads");
                raw.execSQL("ALTER TABLE conversations ADD COLUMN membershipVersion INTEGER NOT NULL DEFAULT 1");
                raw.setVersion(5);
            } finally {
                before.close();
            }
            Field field = ChatLocalDatabase.class.getDeclaredField("MIGRATION_5_6");
            field.setAccessible(true);
            Migration migration = (Migration) field.get(null);
            Field contextField = ChatLocalDatabase.class.getDeclaredField("MIGRATION_6_7");
            contextField.setAccessible(true);
            Migration contextMigration = (Migration) contextField.get(null);
            Field recallField = ChatLocalDatabase.class.getDeclaredField("MIGRATION_7_8");
            recallField.setAccessible(true);
            Migration recallMigration = (Migration) recallField.get(null);
            Field callHistoryField = ChatLocalDatabase.class.getDeclaredField("MIGRATION_8_9");
            callHistoryField.setAccessible(true);
            Field settingsField = ChatLocalDatabase.class.getDeclaredField("MIGRATION_9_10");
            settingsField.setAccessible(true);
            Field uploadsField = ChatLocalDatabase.class.getDeclaredField("MIGRATION_10_11");
            uploadsField.setAccessible(true);
            Field readField = ChatLocalDatabase.class.getDeclaredField("MIGRATION_11_12");
            readField.setAccessible(true);
            ChatLocalDatabase after = Room.databaseBuilder(app, ChatLocalDatabase.class, name)
                    .addMigrations(migration, contextMigration, recallMigration,
                            (Migration) callHistoryField.get(null), (Migration) settingsField.get(null),
                            (Migration) uploadsField.get(null), (Migration) readField.get(null)).build();
            try {
                SupportSQLiteDatabase raw = after.getOpenHelper().getWritableDatabase();
                try (android.database.Cursor rows = raw.query("SELECT COUNT(*) FROM message_outbox")) {
                    require(rows.moveToFirst() && rows.getInt(0) == 0, "Old outbox survived the cutover.");
                }
                require(after.messageDao().getLatest(accountId, conversationId, 1).isEmpty(), "Old messages survived.");
                require(after.conversationSyncStateDao().get(accountId, conversationId) == null, "Old cursor survived.");
                ConversationEntity saved = after.conversationDao().get(accountId, conversationId);
                require(saved != null && "Saved conversation".equals(saved.title)
                        && saved.latestSequence == 0 && saved.keyId == null && !saved.keyReady && saved.keySetupRequired,
                        "Conversation metadata was lost or its key state was stale.");
                require(!saved.notificationsMuted && saved.clearedThroughSequence == null && saved.settingsVersion == 0,
                        "Migrated conversations must have an unmuted, visible history by default.");
                require(saved.readThroughSequence == 0 && saved.pendingReadThroughSequence == 0 && saved.unreadCount == 0,
                        "The unread migration added state to old cached conversations.");

                MessageEntity message = new MessageEntity();
                message.accountId = accountId;
                message.conversationId = conversationId;
                message.sequenceNumber = 20;
                message.keyId = UUID.randomUUID().toString();
                after.messageDao().upsertAll(List.of(message));
                require(after.messageDao().getBySequence(accountId, conversationId, 20).keyId.equals(message.keyId),
                        "Room could not read back the new key ID.");
            } finally {
                after.close();
            }
        } finally {
            app.deleteDatabase(name);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
