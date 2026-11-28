package com.chatapp.android.data.local;

import android.content.Context;

import com.chatapp.android.model.Models;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Small persistence facade for atomic snapshots and cursor-aware encrypted message pages. */
public final class ChatLocalStore {
    private final ChatLocalDatabase database;

    public ChatLocalStore(Context context) {
        this(ChatLocalDatabase.getInstance(context));
    }

    public ChatLocalStore(ChatLocalDatabase database) {
        if (database == null) throw new IllegalArgumentException("database is required.");
        this.database = database;
    }

    public ChatLocalDatabase database() {
        return database;
    }

    /** Upserts a server snapshot, its latest encrypted messages, and prunes removed conversations atomically. */
    public void replaceConversationSnapshot(
            String accountId, List<Models.Conversation> snapshot, String snapshotAt) {
        String scopedAccount = required(accountId, "accountId");
        List<Models.Conversation> safeSnapshot = snapshot == null ? List.of() : snapshot;
        ArrayList<ConversationEntity> conversations = new ArrayList<>(safeSnapshot.size());
        ArrayList<MessageEntity> latestMessages = new ArrayList<>();
        Set<String> conversationIds = new HashSet<>();
        for (Models.Conversation conversation : safeSnapshot) {
            ConversationEntity entity = ConversationEntity.fromConversation(scopedAccount, conversation, snapshotAt);
            conversations.add(entity);
            conversationIds.add(entity.conversationId);
            if (conversation.latestMessage != null) {
                latestMessages.add(MessageEntity.fromWireMessage(
                        scopedAccount, entity.conversationId, conversation.latestMessage));
            }
        }
        List<String> ids = new ArrayList<>(conversationIds);
        database.runInTransaction(() -> {
            // A snapshot response can complete after a newer delta. Keep that monotonic preview
            // metadata while still applying the other server-owned conversation fields below.
            for (ConversationEntity incoming : conversations) {
                ConversationEntity current = database.conversationDao()
                        .get(scopedAccount, incoming.conversationId);
                if (current != null && current.latestSequence > incoming.latestSequence) {
                    incoming.latestSequence = current.latestSequence;
                    incoming.latestActivityAt = current.latestActivityAt;
                }
            }
            if (!conversations.isEmpty()) database.conversationDao().upsertAll(conversations);
            if (!latestMessages.isEmpty()) database.messageDao().upsertAll(latestMessages);
            if (ids.isEmpty()) {
                database.conversationDao().deleteAllForAccount(scopedAccount);
                database.messageDao().deleteAllForAccount(scopedAccount);
                database.conversationSyncStateDao().deleteAllForAccount(scopedAccount);
            } else {
                database.conversationDao().deleteMissingFromSnapshot(scopedAccount, ids);
                database.messageDao().deleteForConversationsMissingFromSnapshot(scopedAccount, ids);
                database.conversationSyncStateDao().deleteForConversationsMissingFromSnapshot(scopedAccount, ids);
            }
        });
    }

    /** Upserts one server conversation without pruning unrelated rows from a possibly stale snapshot. */
    public void upsertConversationSnapshot(String accountId, Models.Conversation conversation, String snapshotAt) {
        String scopedAccount = required(accountId, "accountId");
        ConversationEntity incoming = ConversationEntity.fromConversation(scopedAccount, conversation, snapshotAt);
        MessageEntity latestMessage = conversation.latestMessage == null ? null
                : MessageEntity.fromWireMessage(scopedAccount, incoming.conversationId, conversation.latestMessage);
        database.runInTransaction(() -> {
            MessageEntity latestToStore = latestMessage;
            ConversationEntity current = database.conversationDao()
                    .get(scopedAccount, incoming.conversationId);
            if (current != null && current.latestSequence > incoming.latestSequence) {
                incoming.latestSequence = current.latestSequence;
                incoming.latestActivityAt = current.latestActivityAt;
                latestToStore = null;
            }
            database.conversationDao().upsertAll(List.of(incoming));
            if (latestToStore != null) database.messageDao().upsertAll(List.of(latestToStore));
        });
    }

    /** Replaces the account's friend/request snapshot as one transaction. */
    public void replaceFriendSnapshot(String accountId, List<Models.Friend> snapshot, String snapshotAt) {
        String scopedAccount = required(accountId, "accountId");
        List<Models.Friend> safeSnapshot = snapshot == null ? List.of() : snapshot;
        ArrayList<FriendshipEntity> rows = new ArrayList<>(safeSnapshot.size());
        for (Models.Friend friend : safeSnapshot) {
            rows.add(FriendshipEntity.fromFriend(scopedAccount, friend, snapshotAt));
        }
        database.runInTransaction(() -> {
            database.friendshipDao().deleteAllForAccount(scopedAccount);
            if (!rows.isEmpty()) database.friendshipDao().insertSnapshot(rows);
        });
    }

    public void saveOwnProfile(String accountId, Models.Profile profile, String snapshotAt) {
        ProfileSnapshotEntity row = ProfileSnapshotEntity.fromProfile(accountId, profile, snapshotAt);
        if (!row.accountId.equals(row.profileId)) {
            throw new IllegalArgumentException("Profile snapshot account ID must match the authenticated profile.");
        }
        database.profileSnapshotDao().upsert(row);
    }

    /**
     * Stores one forward delta page and advances its server cursor in the same transaction.
     * syncedThroughSequence must be the server's authoritative scan cursor, not a UI sequence.
     */
    public void persistDeltaPage(
            String accountId,
            String conversationId,
            List<Models.WireMessage> page,
            long syncedThroughSequence,
            String syncedAt) {
        if (syncedThroughSequence < 0) throw new IllegalArgumentException("Sync cursor cannot be negative.");
        List<MessageEntity> rows = mapMessages(accountId, conversationId, page);
        MessageEntity newestPageMessage = newestMessage(rows);
        long pageMaximum = newestPageMessage == null ? 0 : newestPageMessage.sequenceNumber;
        String scopedAccount = required(accountId, "accountId");
        String scopedConversation = required(conversationId, "conversationId");
        database.runInTransaction(() -> {
            if (!rows.isEmpty()) database.messageDao().upsertAll(rows);
            if (newestPageMessage != null) {
                database.conversationDao().advanceLatestMessage(
                        scopedAccount,
                        scopedConversation,
                        newestPageMessage.sequenceNumber,
                        newestPageMessage.createdAt);
            }
            ConversationSyncStateEntity state = database.conversationSyncStateDao()
                    .get(scopedAccount, scopedConversation);
            if (state == null) state = new ConversationSyncStateEntity(scopedAccount, scopedConversation);
            state.lastSyncedSequence = Math.max(
                    state.lastSyncedSequence, Math.max(syncedThroughSequence, pageMaximum));
            state.lastSuccessfulSyncAt = syncedAt;
            database.conversationSyncStateDao().upsert(state);
        });
    }

    /** Stores a backward history page without moving the independent forward delta cursor. */
    public void persistHistoryPage(
            String accountId,
            String conversationId,
            List<Models.WireMessage> page,
            boolean historyComplete,
            String syncedAt) {
        List<MessageEntity> rows = mapMessages(accountId, conversationId, page);
        long pageMinimum = minSequence(rows);
        MessageEntity newestPageMessage = newestMessage(rows);
        String scopedAccount = required(accountId, "accountId");
        String scopedConversation = required(conversationId, "conversationId");
        database.runInTransaction(() -> {
            if (!rows.isEmpty()) database.messageDao().upsertAll(rows);
            if (newestPageMessage != null) {
                database.conversationDao().advanceLatestMessage(
                        scopedAccount,
                        scopedConversation,
                        newestPageMessage.sequenceNumber,
                        newestPageMessage.createdAt);
            }
            ConversationSyncStateEntity state = database.conversationSyncStateDao()
                    .get(scopedAccount, scopedConversation);
            if (state == null) state = new ConversationSyncStateEntity(scopedAccount, scopedConversation);
            if (pageMinimum > 0) {
                state.oldestCachedSequence = state.oldestCachedSequence == 0
                        ? pageMinimum
                        : Math.min(state.oldestCachedSequence, pageMinimum);
            }
            // Reaching the oldest server page is monotonic as messages are appended. A newer
            // latest-page refresh must not erase that proof merely because it contains 20 rows.
            state.historyComplete = state.historyComplete || historyComplete;
            state.lastSuccessfulSyncAt = syncedAt;
            database.conversationSyncStateDao().upsert(state);
        });
    }

    /** Removes every local row for one account during logout/account replacement. */
    public void clearAccount(String accountId) {
        String scopedAccount = required(accountId, "accountId");
        database.runInTransaction(() -> {
            database.messageDao().deleteAllForAccount(scopedAccount);
            database.conversationSyncStateDao().deleteAllForAccount(scopedAccount);
            database.conversationDao().deleteAllForAccount(scopedAccount);
            database.friendshipDao().deleteAllForAccount(scopedAccount);
            database.profileSnapshotDao().deleteForAccount(scopedAccount);
        });
    }

    public void clearOutbox(String accountId) {
        String scopedAccount = required(accountId, "accountId");
        database.messageOutboxDao().deleteAllForAccount(scopedAccount);
    }

    /** Atomically replaces the queued packet with the canonical server-acknowledged encrypted row. */
    public void acknowledgeOutboxMessage(String accountId, String conversationId,
            String clientMessageId, Models.WireMessage wireMessage) {
        String account = required(accountId, "accountId");
        MessageEntity serverRow = MessageEntity.fromWireMessage(account, conversationId, wireMessage);
        database.runInTransaction(() -> {
            database.messageDao().upsertAll(List.of(serverRow));
            database.conversationDao().advanceLatestMessage(
                    account, conversationId, wireMessage.sequenceNumber, wireMessage.createdAt);
            database.messageOutboxDao().delete(account, clientMessageId);
        });
    }

    private static List<MessageEntity> mapMessages(
            String accountId, String conversationId, List<Models.WireMessage> page) {
        List<Models.WireMessage> safePage = page == null ? List.of() : page;
        ArrayList<MessageEntity> rows = new ArrayList<>(safePage.size());
        for (Models.WireMessage message : safePage) {
            rows.add(MessageEntity.fromWireMessage(accountId, conversationId, message));
        }
        return rows;
    }

    private static MessageEntity newestMessage(List<MessageEntity> rows) {
        MessageEntity newest = null;
        for (MessageEntity row : rows) {
            if (newest == null || row.sequenceNumber > newest.sequenceNumber) newest = row;
        }
        return newest;
    }

    private static long minSequence(List<MessageEntity> rows) {
        long sequence = Long.MAX_VALUE;
        for (MessageEntity row : rows) sequence = Math.min(sequence, row.sequenceNumber);
        return sequence == Long.MAX_VALUE ? 0 : sequence;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }
}
