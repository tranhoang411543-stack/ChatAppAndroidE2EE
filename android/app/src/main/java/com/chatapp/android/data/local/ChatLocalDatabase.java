package com.chatapp.android.data.local;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

/** App-private Room database. Room's main-thread query allowance is intentionally left disabled. */
@Database(
        entities = {
                ConversationEntity.class,
                MessageEntity.class,
                FriendshipEntity.class,
                ProfileSnapshotEntity.class,
                ConversationSyncStateEntity.class,
                MessageOutboxEntity.class
        },
        version = 4,
        exportSchema = false)
public abstract class ChatLocalDatabase extends RoomDatabase {
    private static volatile ChatLocalDatabase instance;

    public abstract ConversationDao conversationDao();
    public abstract MessageDao messageDao();
    public abstract FriendshipDao friendshipDao();
    public abstract ProfileSnapshotDao profileSnapshotDao();
    public abstract ConversationSyncStateDao conversationSyncStateDao();
    public abstract MessageOutboxDao messageOutboxDao();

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

    public static ChatLocalDatabase getInstance(Context context) {
        ChatLocalDatabase current = instance;
        if (current != null) return current;
        synchronized (ChatLocalDatabase.class) {
            current = instance;
            if (current == null) {
                current = Room.databaseBuilder(
                                context.getApplicationContext(),
                                ChatLocalDatabase.class,
                                "chat_local.db")
                        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                        .build();
                instance = current;
            }
        }
        return current;
    }
}
