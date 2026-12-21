package com.chatapp.android.data.local;

import android.content.Context;

import com.chatapp.android.model.Models;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
        Set<String> conversationIds = new HashSet<>();
        for (Models.Conversation conversation : safeSnapshot) {
            conversationIds.add(conversation.id.toString());
        }
        List<String> ids = new ArrayList<>(conversationIds);
        database.runInTransaction(() -> {
            saveConversationSnapshots(scopedAccount, safeSnapshot, snapshotAt);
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
        String account = required(accountId, "accountId");
        database.runInTransaction(() -> saveConversationSnapshots(account, List.of(conversation), snapshotAt));
    }

    private void saveConversationSnapshots(String account, List<Models.Conversation> snapshot, String snapshotAt) {
        List<ConversationEntity> conversations = new ArrayList<>(snapshot.size());
        List<MessageEntity> previews = new ArrayList<>();
        for (Models.Conversation conversation : snapshot) {
            ConversationEntity incoming = ConversationEntity.fromConversation(account, conversation, snapshotAt);
            ConversationEntity current = database.conversationDao().get(account, incoming.conversationId);
            if (current != null && current.latestSequence > incoming.latestSequence) {
                incoming.latestSequence = current.latestSequence;
                incoming.latestActivityAt = current.latestActivityAt;
                if (current.settingsVersion >= incoming.settingsVersion) incoming.unreadCount = current.unreadCount;
            }
            if (current != null && current.settingsVersion > incoming.settingsVersion) {
                incoming.applySettings(current.settings());
                incoming.unreadCount = current.unreadCount;
            }
            if (current != null && current.pendingReadThroughSequence > incoming.acknowledgedReadThroughSequence()) {
                incoming.pendingReadThroughSequence = current.pendingReadThroughSequence;
            }
            if (incoming.effectiveReadThroughSequence() >= incoming.latestSequence) incoming.unreadCount = 0;
            if (incoming.clearedThroughSequence != null
                    && (current == null || !incoming.clearedThroughSequence.equals(current.clearedThroughSequence))) {
                database.messageDao().deleteThrough(account, incoming.conversationId, incoming.clearedThroughSequence);
            }
            if (conversation.latestMessage != null
                    && !incoming.settings().hidesSequence(conversation.latestMessage.sequenceNumber)) {
                previews.add(MessageEntity.fromWireMessage(account, incoming.conversationId, conversation.latestMessage));
            }
            conversations.add(incoming);
        }
        if (!conversations.isEmpty()) database.conversationDao().upsertAll(conversations);
        storeMessages(account, previews);
    }

    public Models.ConversationSettings saveConversationSettings(
            String account, String conversation, Models.ConversationSettings settings) {
        return database.runInTransaction(() -> {
            ConversationEntity current = database.conversationDao().get(account, conversation);
            if (current == null) return settings;
            if (current.settingsVersion >= settings.version()) return current.settings();
            if (settings.clearedThroughSequence() != null
                    && !settings.clearedThroughSequence().equals(current.clearedThroughSequence)) {
                database.messageDao().deleteThrough(account, conversation, settings.clearedThroughSequence());
            }
            current.applySettings(settings);
            if (current.pendingReadThroughSequence <= current.acknowledgedReadThroughSequence()) {
                current.pendingReadThroughSequence = 0;
            }
            if (current.effectiveReadThroughSequence() >= current.latestSequence) current.unreadCount = 0;
            database.conversationDao().upsertAll(List.of(current));
            return settings;
        });
    }

    private List<Models.WireMessage> visiblePage(String account, String conversation, List<Models.WireMessage> page) {
        if (page == null || page.isEmpty()) return List.of();
        ConversationEntity row = database.conversationDao().get(account, conversation);
        if (row == null || row.clearedThroughSequence == null) return page;
        List<Models.WireMessage> visible = new ArrayList<>(page.size());
        for (Models.WireMessage message : page) {
            if (message.sequenceNumber > row.clearedThroughSequence) visible.add(message);
        }
        return visible;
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
        String scopedAccount = required(accountId, "accountId");
        String scopedConversation = required(conversationId, "conversationId");
        database.runInTransaction(() -> {
            List<MessageEntity> rows = mapMessages(scopedAccount, scopedConversation,
                    visiblePage(scopedAccount, scopedConversation, page));
            MessageEntity newestPageMessage = newestMessage(rows);
            long pageMaximum = newestPageMessage == null ? 0 : newestPageMessage.sequenceNumber;
            storeMessages(scopedAccount, rows);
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
    public List<Models.WireMessage> persistHistoryPage(
            String accountId,
            String conversationId,
            List<Models.WireMessage> page,
            boolean historyComplete,
            String syncedAt) {
        String scopedAccount = required(accountId, "accountId");
        String scopedConversation = required(conversationId, "conversationId");
        return database.runInTransaction(() -> {
            List<Models.WireMessage> visible = visiblePage(scopedAccount, scopedConversation, page);
            List<MessageEntity> rows = mapMessages(scopedAccount, scopedConversation, visible);
            long pageMinimum = minSequence(rows);
            MessageEntity newestPageMessage = newestMessage(rows);
            storeMessages(scopedAccount, rows);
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
            return visible;
        });
    }

    /** Removes every local row for one account during logout/account replacement. */
    public void clearAccount(String accountId) {
        String scopedAccount = required(accountId, "accountId");
        database.runInTransaction(() -> {
            database.messageDao().deleteAllForAccount(scopedAccount);
            database.messageRecallDao().deleteForAccount(scopedAccount);
            database.attachmentUploadDao().deleteAllForAccount(scopedAccount);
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
            ConversationEntity current = database.conversationDao().get(account, conversationId);
            if (current == null || !current.settings().hidesSequence(wireMessage.sequenceNumber)) {
                storeMessages(account, List.of(serverRow));
                database.conversationDao().advanceLatestMessage(
                        account, conversationId, wireMessage.sequenceNumber, wireMessage.createdAt);
            }
            database.messageOutboxDao().delete(account, clientMessageId);
            database.attachmentUploadDao().delete(account, clientMessageId);
        });
    }

    public void recordMessageRecall(String account, String conversation, Models.MessageRecall recall) {
        saveRecalls(account, conversation, List.of(recall), false);
    }

    public void persistRecallPage(String account, String conversation, List<Models.MessageRecall> page) {
        saveRecalls(account, conversation, page, true);
    }

    private void saveRecalls(String account, String conversation, List<Models.MessageRecall> recalls, boolean ordered) {
        if (recalls.isEmpty()) return;
        List<MessageRecallEntity> rows = new ArrayList<>(recalls.size());
        for (Models.MessageRecall recall : recalls) {
            rows.add(new MessageRecallEntity(account, conversation, recall.messageId().toString(),
                    recall.recalledAt(), ordered ? recall.sequence() : 0));
        }
        database.runInTransaction(() -> {
            if (ordered) database.messageRecallDao().upsertPage(rows);
            else database.messageRecallDao().insertKnown(rows);
            for (MessageRecallEntity row : rows) {
                database.messageDao().applyRecall(account, conversation, row.messageId, row.recalledAt);
            }
        });
    }

    /** Runs in the same transaction as the upsert, so a delayed history page cannot undo a recall. */
    private void storeMessages(String account, List<MessageEntity> messages) {
        final int batchSize = 200;
        for (int start = 0; start < messages.size(); start += batchSize) {
            List<MessageEntity> batch = messages.subList(start, Math.min(messages.size(), start + batchSize));
            List<MessageRecallEntity> known = new ArrayList<>();
            List<String> ids = new ArrayList<>(batch.size());
            for (MessageEntity message : batch) {
                ids.add(message.messageId);
                if (message.recalledAt != null) {
                    known.add(new MessageRecallEntity(account, message.conversationId, message.messageId, message.recalledAt, 0));
                }
            }
            if (!known.isEmpty()) database.messageRecallDao().insertKnown(known);
            Map<String, String> timestamps = new HashMap<>();
            for (MessageRecallEntity recall : database.messageRecallDao().find(account, ids)) {
                timestamps.put(recall.messageId, recall.recalledAt);
            }
            for (MessageEntity message : batch) {
                String recalledAt = timestamps.get(message.messageId);
                if (recalledAt != null) message.applyRecall(recalledAt);
            }
            database.messageDao().upsertAll(batch);
            List<String> sentAttachments = new ArrayList<>();
            for (MessageEntity message : batch) {
                if (account.equals(message.senderUserId) && "ATTACHMENT".equals(message.packetKind)) {
                    sentAttachments.add(message.clientMessageId);
                }
            }
            if (!sentAttachments.isEmpty()) database.attachmentUploadDao().deleteAcknowledged(account, sentAttachments);
        }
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
