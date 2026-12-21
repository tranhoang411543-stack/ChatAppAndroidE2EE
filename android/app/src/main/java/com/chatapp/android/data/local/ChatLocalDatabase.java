package com.chatapp.android.data.local;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Iterator;
import java.util.stream.Stream;

/** App-private Room database. Room's main-thread query allowance is intentionally left disabled. */
@Database(
        entities = {
                ConversationEntity.class,
                MessageEntity.class,
                FriendshipEntity.class,
                ProfileSnapshotEntity.class,
                ConversationSyncStateEntity.class,
                MessageOutboxEntity.class,
                MessageRecallEntity.class,
                AttachmentUploadEntity.class
        },
        version = 12,
        exportSchema = false)
public abstract class ChatLocalDatabase extends RoomDatabase {
    private static volatile ChatLocalDatabase instance;

    public abstract ConversationDao conversationDao();
    public abstract MessageDao messageDao();
    public abstract FriendshipDao friendshipDao();
    public abstract ProfileSnapshotDao profileSnapshotDao();
    public abstract ConversationSyncStateDao conversationSyncStateDao();
    public abstract MessageOutboxDao messageOutboxDao();
    public abstract MessageRecallDao messageRecallDao();
    public abstract AttachmentUploadDao attachmentUploadDao();

    private static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("CREATE TABLE IF NOT EXISTS `message_outbox` (`accountId` TEXT NOT NULL, `clientMessageId` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `senderDeviceId` TEXT NOT NULL, `senderUserId` TEXT NOT NULL, `membershipVersion` INTEGER NOT NULL, `protocolVersion` INTEGER NOT NULL, `packetKind` TEXT NOT NULL, `nonce` TEXT NOT NULL, `ciphertext` TEXT NOT NULL, `createdAt` TEXT NOT NULL, `state` TEXT NOT NULL, `failureCode` TEXT, PRIMARY KEY(`accountId`, `clientMessageId`))");
            database.execSQL("CREATE INDEX IF NOT EXISTS `index_message_outbox_accountId_conversationId_createdAt` ON `message_outbox` (`accountId`, `conversationId`, `createdAt`)");
        }
    };

    private static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE `message_outbox` ADD COLUMN `attemptCount` INTEGER NOT NULL DEFAULT 0");
            database.execSQL("ALTER TABLE `message_outbox` ADD COLUMN `lastAttemptAtEpochMillis` INTEGER NOT NULL DEFAULT 0");
            database.execSQL("ALTER TABLE `message_outbox` ADD COLUMN `nextRetryAtEpochMillis` INTEGER NOT NULL DEFAULT 0");
        }
    };

    private static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE `conversations` ADD COLUMN `groupAvatarId` TEXT");
        }
    };

    private static final Migration MIGRATION_4_5 = new Migration(4, 5) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("DROP TABLE messages");
            database.execSQL("CREATE TABLE messages (accountId TEXT NOT NULL, messageId TEXT NOT NULL, " +
                    "conversationId TEXT NOT NULL, clientMessageId TEXT NOT NULL, senderDeviceId TEXT NOT NULL, " +
                    "senderUserId TEXT NOT NULL, membershipVersion INTEGER NOT NULL, sequenceNumber INTEGER NOT NULL, " +
                    "keyId TEXT NOT NULL, packetKind TEXT NOT NULL, nonce TEXT NOT NULL, ciphertext TEXT NOT NULL, " +
                    "createdAt TEXT NOT NULL, attachmentIdsJson TEXT NOT NULL, PRIMARY KEY(accountId,messageId))");
            database.execSQL("CREATE UNIQUE INDEX index_messages_accountId_conversationId_sequenceNumber ON messages(accountId,conversationId,sequenceNumber)");
            database.execSQL("CREATE UNIQUE INDEX index_messages_accountId_senderDeviceId_clientMessageId ON messages(accountId,senderDeviceId,clientMessageId)");
            database.execSQL("CREATE INDEX index_messages_accountId_conversationId_createdAt ON messages(accountId,conversationId,createdAt)");
            database.execSQL("DROP TABLE message_outbox");
            database.execSQL("CREATE TABLE message_outbox (accountId TEXT NOT NULL, clientMessageId TEXT NOT NULL, " +
                    "conversationId TEXT NOT NULL, senderDeviceId TEXT NOT NULL, senderUserId TEXT NOT NULL, " +
                    "membershipVersion INTEGER NOT NULL, keyId TEXT NOT NULL, packetKind TEXT NOT NULL, nonce TEXT NOT NULL, " +
                    "ciphertext TEXT NOT NULL, createdAt TEXT NOT NULL, state TEXT NOT NULL, failureCode TEXT, " +
                    "attemptCount INTEGER NOT NULL DEFAULT 0, lastAttemptAtEpochMillis INTEGER NOT NULL DEFAULT 0, " +
                    "nextRetryAtEpochMillis INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(accountId,clientMessageId))");
            database.execSQL("CREATE INDEX index_message_outbox_accountId_conversationId_createdAt ON message_outbox(accountId,conversationId,createdAt)");
            database.execSQL("DELETE FROM conversation_sync_state");
            database.execSQL("UPDATE conversations SET latestSequence=0,keyReady=0,keySetupRequired=1");
        }
    };

    private static final Migration MIGRATION_5_6 = new Migration(5, 6) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("DROP TABLE messages");
            database.execSQL("CREATE TABLE messages (accountId TEXT NOT NULL, messageId TEXT NOT NULL, " +
                    "conversationId TEXT NOT NULL, clientMessageId TEXT NOT NULL, senderDeviceId TEXT NOT NULL, " +
                    "senderUserId TEXT NOT NULL, sequenceNumber INTEGER NOT NULL, " +
                    "keyId TEXT NOT NULL, packetKind TEXT NOT NULL, nonce TEXT NOT NULL, ciphertext TEXT NOT NULL, " +
                    "createdAt TEXT NOT NULL, attachmentIdsJson TEXT NOT NULL, PRIMARY KEY(accountId,messageId))");
            database.execSQL("CREATE UNIQUE INDEX index_messages_accountId_conversationId_sequenceNumber ON messages(accountId,conversationId,sequenceNumber)");
            database.execSQL("CREATE UNIQUE INDEX index_messages_accountId_senderDeviceId_clientMessageId ON messages(accountId,senderDeviceId,clientMessageId)");
            database.execSQL("CREATE INDEX index_messages_accountId_conversationId_createdAt ON messages(accountId,conversationId,createdAt)");
            database.execSQL("DROP TABLE message_outbox");
            database.execSQL("CREATE TABLE message_outbox (accountId TEXT NOT NULL, clientMessageId TEXT NOT NULL, " +
                    "conversationId TEXT NOT NULL, senderDeviceId TEXT NOT NULL, senderUserId TEXT NOT NULL, " +
                    "keyId TEXT NOT NULL, packetKind TEXT NOT NULL, nonce TEXT NOT NULL, " +
                    "ciphertext TEXT NOT NULL, createdAt TEXT NOT NULL, state TEXT NOT NULL, failureCode TEXT, " +
                    "attemptCount INTEGER NOT NULL DEFAULT 0, lastAttemptAtEpochMillis INTEGER NOT NULL DEFAULT 0, " +
                    "nextRetryAtEpochMillis INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(accountId,clientMessageId))");
            database.execSQL("CREATE INDEX index_message_outbox_accountId_conversationId_createdAt ON message_outbox(accountId,conversationId,createdAt)");
            database.execSQL("DELETE FROM conversation_sync_state");
            database.execSQL("CREATE TABLE conversations_next (accountId TEXT NOT NULL, conversationId TEXT NOT NULL, " +
                    "type TEXT NOT NULL, title TEXT, groupAvatarId TEXT, ownerUserId TEXT, keyId TEXT, status TEXT NOT NULL, " +
                    "keyReady INTEGER NOT NULL, keySetupRequired INTEGER NOT NULL, memberUserIdsJson TEXT NOT NULL, " +
                    "memberDisplayNamesJson TEXT NOT NULL, latestSequence INTEGER NOT NULL, latestActivityAt TEXT, " +
                    "snapshotAt TEXT, PRIMARY KEY(accountId,conversationId))");
            database.execSQL("INSERT INTO conversations_next (accountId,conversationId,type,title,groupAvatarId,ownerUserId," +
                    "status,keyReady,keySetupRequired,memberUserIdsJson,memberDisplayNamesJson,latestSequence,latestActivityAt,snapshotAt) " +
                    "SELECT accountId,conversationId,type,title,groupAvatarId,ownerUserId,status,0,1,memberUserIdsJson," +
                    "memberDisplayNamesJson,0,latestActivityAt,snapshotAt FROM conversations");
            database.execSQL("DROP TABLE conversations");
            database.execSQL("ALTER TABLE conversations_next RENAME TO conversations");
            database.execSQL("CREATE INDEX index_conversations_accountId_latestActivityAt ON conversations(accountId,latestActivityAt)");
        }
    };

    private static final Migration MIGRATION_6_7 = new Migration(6, 7) {
        @Override public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE messages ADD COLUMN contextNonce TEXT");
            database.execSQL("ALTER TABLE messages ADD COLUMN contextCiphertext TEXT");
            database.execSQL("ALTER TABLE message_outbox ADD COLUMN contextNonce TEXT");
            database.execSQL("ALTER TABLE message_outbox ADD COLUMN contextCiphertext TEXT");
        }
    };

    private static final Migration MIGRATION_7_8 = new Migration(7, 8) {
        @Override public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE messages ADD COLUMN recalledAt TEXT");
            database.execSQL("CREATE TABLE IF NOT EXISTS message_recalls (accountId TEXT NOT NULL, " +
                    "conversationId TEXT NOT NULL, messageId TEXT NOT NULL, recalledAt TEXT NOT NULL, " +
                    "sequence INTEGER NOT NULL, PRIMARY KEY(accountId,messageId))");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_message_recalls_accountId_conversationId_sequence " +
                    "ON message_recalls(accountId,conversationId,sequence)");
        }
    };

    private static final Migration MIGRATION_8_9 = new Migration(8, 9) {
        @Override public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE messages ADD COLUMN callMedia TEXT");
            database.execSQL("ALTER TABLE messages ADD COLUMN callOutcome TEXT");
            database.execSQL("ALTER TABLE messages ADD COLUMN callDurationSeconds INTEGER");
            // Older builds could advance past call rows while talking to a newer server.
            // Rescan direct chats once, keeping their cached messages available meanwhile.
            database.execSQL("UPDATE conversation_sync_state SET lastSyncedSequence=-1,historyComplete=0 "
                    + "WHERE EXISTS (SELECT 1 FROM conversations WHERE type='DIRECT' "
                    + "AND conversations.accountId=conversation_sync_state.accountId "
                    + "AND conversations.conversationId=conversation_sync_state.conversationId)");
        }
    };

    private static final Migration MIGRATION_9_10 = new Migration(9, 10) {
        @Override public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE conversations ADD COLUMN notificationsMuted INTEGER NOT NULL DEFAULT 0");
            database.execSQL("ALTER TABLE conversations ADD COLUMN clearedThroughSequence INTEGER");
            database.execSQL("ALTER TABLE conversations ADD COLUMN settingsVersion INTEGER NOT NULL DEFAULT 0");
        }
    };

    private static final Migration MIGRATION_10_11 = new Migration(10, 11) {
        @Override public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("CREATE TABLE attachment_uploads (accountId TEXT NOT NULL, conversationId TEXT NOT NULL, " +
                    "clientMessageId TEXT NOT NULL, attachmentId TEXT NOT NULL, senderDeviceId TEXT NOT NULL, createdAt TEXT NOT NULL, " +
                    "PRIMARY KEY(accountId,clientMessageId))");
            database.execSQL("CREATE INDEX index_attachment_uploads_accountId_conversationId_createdAt " +
                    "ON attachment_uploads(accountId,conversationId,createdAt)");
        }
    };

    private static final Migration MIGRATION_11_12 = new Migration(11, 12) {
        @Override public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE conversations ADD COLUMN readThroughSequence INTEGER NOT NULL DEFAULT 0");
            database.execSQL("ALTER TABLE conversations ADD COLUMN pendingReadThroughSequence INTEGER NOT NULL DEFAULT 0");
            database.execSQL("ALTER TABLE conversations ADD COLUMN unreadCount INTEGER NOT NULL DEFAULT 0");
        }
    };

    public static ChatLocalDatabase getInstance(Context context) {
        ChatLocalDatabase current = instance;
        if (current != null) return current;
        synchronized (ChatLocalDatabase.class) {
            current = instance;
            if (current == null) {
                Context app = context.getApplicationContext();
                current = Room.databaseBuilder(
                                app,
                                ChatLocalDatabase.class,
                                "chat_local.db")
                        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                                MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
                                MIGRATION_11_12)
                        .addCallback(new Callback() {
                            @Override public void onOpen(SupportSQLiteDatabase db) {
                                removePreviousChatPreviews(app);
                            }
                        })
                        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                        .build();
                instance = current;
            }
        }
        return current;
    }

    private static void removePreviousChatPreviews(Context app) {
        SharedPreferences maintenance = app.getSharedPreferences("chat_local_maintenance", Context.MODE_PRIVATE);
        if (maintenance.getBoolean("removed_pre_cutover_chat_previews", false)) return;
        for (String name : new String[] {"chat-image-previews", "chatapp-upload", "unified-chat-image-previews", "unified-chat-upload"}) {
            Path directory = app.getCacheDir().toPath().resolve(name);
            if (!Files.exists(directory)) continue;
            try (Stream<Path> entries = Files.walk(directory)) {
                Iterator<Path> paths = entries.sorted(Comparator.reverseOrder()).iterator();
                while (paths.hasNext()) Files.deleteIfExists(paths.next());
            } catch (IOException | java.io.UncheckedIOException failure) {
                Log.w("ChatLocalDatabase", "Could not clear an outdated chat cache.");
                return;
            }
        }
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        if (manager != null) {
            for (StatusBarNotification notification : manager.getActiveNotifications()) {
                String tag = notification.getTag();
                if (tag != null && tag.startsWith("message-")) manager.cancel(tag, notification.getId());
            }
        }
        maintenance.edit().putBoolean("removed_pre_cutover_chat_previews", true).apply();
    }
}
