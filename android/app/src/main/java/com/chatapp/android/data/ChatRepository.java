package com.chatapp.android.data;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MediatorLiveData;
import androidx.lifecycle.Transformations;

import com.chatapp.android.data.local.ChatLocalStore;
import com.chatapp.android.data.local.ConversationEntity;
import com.chatapp.android.data.local.ConversationSyncStateEntity;
import com.chatapp.android.data.local.FriendshipEntity;
import com.chatapp.android.data.local.MessageEntity;
import com.chatapp.android.data.local.MessageOutboxEntity;
import com.chatapp.android.data.local.ProfileSnapshotEntity;
import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.realtime.RealtimeSocket;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Cache-first access to account-scoped chat data. Observers read Room; remote refreshes are
 * coordinated separately and persist only server wire packets (ciphertext/envelopes).
 */
public final class ChatRepository implements AutoCloseable {
    public static final int HISTORY_PAGE_SIZE = 20;
    private static final int SEARCH_CONTEXT_SIZE = 10;
    private static final long OUTBOX_RETRY_BASE_DELAY_MS = 30_000L;
    private static final long OUTBOX_RETRY_MAX_DELAY_MS = 30 * 60_000L;
    private static final int OUTBOX_MAX_AUTOMATIC_ATTEMPTS = 8;

    public interface Callback<T> {
        void onSuccess(T value);

        void onFailure(Exception failure);
    }

    /** A bounded encrypted history result. Plaintext is intentionally not represented here. */
    public static final class HistoryPage {
        public final List<Models.WireMessage> messages;
        public final boolean hasMore;
        public final boolean historyComplete;
        public final boolean fromCache;
        public final Exception refreshFailure;

        public HistoryPage(List<Models.WireMessage> messages, boolean hasMore, boolean historyComplete,
                boolean fromCache, Exception refreshFailure) {
            this.messages = messages == null ? List.of() : List.copyOf(messages);
            this.hasMore = hasMore;
            this.historyComplete = historyComplete;
            this.fromCache = fromCache;
            this.refreshFailure = refreshFailure;
        }
    }

    private final ChatLocalStore localStore;
    private final ApiClient api;
    private final Context appContext;
    private final ExecutorService databaseExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SyncCoordinator syncCoordinator;
    private final Map<String, OutboxDrain> outboxDrains = new HashMap<>();

    public ChatRepository(Context context, ApiClient api) {
        this(context, api, new ChatLocalStore(context));
    }

    public ChatRepository(Context context, ApiClient api, ChatLocalStore localStore) {
        if (context == null) throw new IllegalArgumentException("context is required.");
        if (api == null) throw new IllegalArgumentException("api is required.");
        if (localStore == null) throw new IllegalArgumentException("localStore is required.");
        this.api = api;
        this.localStore = localStore;
        this.appContext = context.getApplicationContext();
        this.syncCoordinator = new SyncCoordinator(
                api, localStore, databaseExecutor, mainHandler);
    }

    /** Observes cached conversation metadata and all latest encrypted previews as one batch. */
    public LiveData<List<Models.Conversation>> observeConversations(String accountId) {
        String account = required(accountId, "accountId");
        MediatorLiveData<List<Models.Conversation>> result = new MediatorLiveData<>();
        Map<String, ConversationEntity> rowsById = new LinkedHashMap<>();
        Map<String, MessageEntity> latestMessages = new LinkedHashMap<>();
        boolean[] conversationsLoaded = {false};
        boolean[] previewsLoaded = {false};

        LiveData<List<ConversationEntity>> conversationSource =
                localStore.database().conversationDao().observeForAccount(account);
        LiveData<List<MessageEntity>> previewSource =
                localStore.database().messageDao().observeLatestForAccount(account);
        result.addSource(conversationSource, rows -> {
            List<ConversationEntity> safeRows = rows == null ? List.of() : rows;
            rowsById.clear();
            for (ConversationEntity row : safeRows) {
                rowsById.put(row.conversationId, row);
            }
            conversationsLoaded[0] = true;
            if (previewsLoaded[0]) {
                publishConversations(result, new ArrayList<>(rowsById.values()), latestMessages);
            }
        });
        result.addSource(previewSource, rows -> {
            latestMessages.clear();
            if (rows != null) {
                for (MessageEntity row : rows) latestMessages.put(row.conversationId, row);
            }
            previewsLoaded[0] = true;
            if (conversationsLoaded[0]) {
                publishConversations(result, new ArrayList<>(rowsById.values()), latestMessages);
            }
        });
        return result;
    }

    /** Observes only the newest bounded page, so timeline callbacks never materialize full history. */
    public LiveData<List<Models.WireMessage>> observeLatestMessages(
            String accountId, UUID conversationId, int limit) {
        String account = required(accountId, "accountId");
        String conversation = requiredId(conversationId, "conversationId");
        int boundedLimit = Math.max(1, Math.min(HISTORY_PAGE_SIZE, limit));
        return Transformations.map(
                localStore.database().messageDao().observeLatest(account, conversation, boundedLimit), rows -> {
                    ArrayList<Models.WireMessage> messages = new ArrayList<>();
                    if (rows != null) for (MessageEntity row : rows) messages.add(row.toWireMessage());
                    return messages;
                });
    }

    /** Observes encrypted local text packets that have not yet received a server ACK. */
    public LiveData<List<MessageOutboxEntity>> observeOutbox(String accountId, UUID conversationId) {
        return localStore.database().messageOutboxDao().observeConversation(
                required(accountId, "accountId"), requiredId(conversationId, "conversationId"));
    }

    /** Persists ciphertext before the composer can be cleared or a network request is attempted. */
    public void enqueueTextMessage(String accountId, UUID conversationId, UUID senderDeviceId,
            UUID senderUserId, com.chatapp.android.crypto.MessageCrypto.EncryptedPacket packet,
            Callback<Void> callback) {
        String account = required(accountId, "accountId");
        MessageOutboxEntity row = MessageOutboxEntity.fromPacket(
                account, conversationId, senderDeviceId, senderUserId, packet, SyncCoordinator.nowIso());
        long generation = syncCoordinator.generationForAccount(account);
        databaseExecutor.execute(() -> {
            try {
                if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                MessageOutboxEntity existing = localStore.database().messageOutboxDao()
                        .get(account, row.clientMessageId);
                if (existing == null) localStore.database().messageOutboxDao().insert(row);
                OutboxJobScheduler.schedule(appContext, account);
                if (syncCoordinator.isGenerationCurrent(account, generation)) postSuccess(callback, null);
            } catch (Exception exception) {
                postFailure(callback, exception);
            }
        });
    }

    /** Retries a user-selected failed packet with the exact same idempotency key and ciphertext. */
    public void retryOutboxMessage(String accountId, UUID clientMessageId, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        String messageId = requiredId(clientMessageId, "clientMessageId");
        databaseExecutor.execute(() -> {
            try {
                localStore.database().messageOutboxDao().resetForManualRetry(account, messageId);
                OutboxJobScheduler.schedule(appContext, account);
                postSuccess(callback, null);
            } catch (Exception exception) {
                postFailure(callback, exception);
            }
        });
    }

    public void removeOutboxMessage(String accountId, UUID clientMessageId, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        String messageId = requiredId(clientMessageId, "clientMessageId");
        databaseExecutor.execute(() -> {
            try {
                localStore.database().messageOutboxDao().delete(account, messageId);
                postSuccess(callback, null);
            } catch (Exception exception) {
                postFailure(callback, exception);
            }
        });
    }

    /** Sends queued packets in creation order. A process restart can safely retry SENDING rows. */
    public void flushOutbox(String accountId, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        synchronized (outboxDrains) {
            OutboxDrain drain = outboxDrains.computeIfAbsent(account, ignored -> new OutboxDrain());
            if (callback != null) drain.callbacks.add(callback);
            drain.requested = true;
            if (drain.running) return;
            drain.running = true;
            drain.requested = false;
            drain.failure = null;
        }
        databaseExecutor.execute(() -> drainNextOutboxMessage(account));
    }

    /** Schedules the persisted Android job as a process-death/reboot recovery path. */
    public void scheduleOutboxRecovery(String accountId) {
        OutboxJobScheduler.schedule(appContext, required(accountId, "accountId"));
    }

    private void drainNextOutboxMessage(String accountId) {
        com.chatapp.android.model.Session activeSession = api.currentSessionOrNull();
        if (activeSession == null || !accountId.equals(activeSession.userId().toString())) {
            recordOutboxDrainFailure(accountId, new ApiClient.ApiFailure(
                    0, "ACCOUNT_SESSION_CHANGED", "Tài khoản đã thay đổi."));
            finishOutboxDrain(accountId);
            return;
        }
        final MessageOutboxEntity row;
        try {
            List<MessageOutboxEntity> pending = localStore.database().messageOutboxDao().getRetryable(accountId);
            if (pending.isEmpty()) {
                finishOutboxDrain(accountId);
                return;
            }
            row = pending.get(0);
            if (row.nextRetryAtEpochMillis > System.currentTimeMillis()) {
                recordOutboxDrainFailure(accountId, new ApiClient.ApiFailure(
                        0, "OUTBOX_RETRY_DEFERRED", "Tin nhắn đang chờ đến lượt thử lại."));
                finishOutboxDrain(accountId);
                return;
            }
            localStore.database().messageOutboxDao().markSending(
                    accountId, row.clientMessageId, System.currentTimeMillis());
        } catch (Exception exception) {
            recordOutboxDrainFailure(accountId, exception);
            finishOutboxDrain(accountId);
            return;
        }
        try {
            api.sendOutboxMessage(accountId, UUID.fromString(row.conversationId), row.toPacket(),
                    new ApiClient.Callback<>() {
                        @Override public void onSuccess(Models.WireMessage message) {
                            databaseExecutor.execute(() -> {
                                try {
                                    localStore.acknowledgeOutboxMessage(accountId, row.conversationId,
                                            row.clientMessageId, message);
                                    drainNextOutboxMessage(accountId);
                                } catch (Exception exception) {
                                    recordOutboxDrainFailure(accountId, exception);
                                    finishOutboxDrain(accountId);
                                }
                            });
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            databaseExecutor.execute(() -> {
                                boolean retryable = "NO_NETWORK".equals(failure.code())
                                        || "NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())
                                        || "ACCOUNT_SESSION_CHANGED".equals(failure.code());
                                boolean staleKey = "MEMBERSHIP_VERSION_STALE".equals(failure.code())
                                        || "CONVERSATION_KEYS_NOT_READY".equals(failure.code());
                                MessageOutboxEntity attempted = localStore.database().messageOutboxDao()
                                        .get(accountId, row.clientMessageId);
                                boolean retryLimitReached = retryable && attempted != null
                                        && attempted.attemptCount >= OUTBOX_MAX_AUTOMATIC_ATTEMPTS;
                                long nextRetryAt = retryable && !retryLimitReached && attempted != null
                                        ? nextOutboxRetryAt(attempted.attemptCount) : 0L;
                                localStore.database().messageOutboxDao().updateStateAndRetryAt(accountId,
                                        row.clientMessageId,
                                        retryLimitReached ? MessageOutboxEntity.FAILED
                                                : retryable ? MessageOutboxEntity.PENDING
                                                : staleKey ? MessageOutboxEntity.WAITING_FOR_KEY_REFRESH
                                                : MessageOutboxEntity.FAILED,
                                        retryLimitReached ? "RETRY_LIMIT_REACHED" : failure.code(), nextRetryAt);
                                recordOutboxDrainFailure(accountId, retryLimitReached
                                        ? new ApiClient.ApiFailure(0, "OUTBOX_RETRY_LIMIT_REACHED",
                                                "Tin nhắn tạm dừng sau nhiều lần gửi không thành công.")
                                        : failure);
                                if (retryable && !retryLimitReached) finishOutboxDrain(accountId);
                                else drainNextOutboxMessage(accountId);
                            });
                        }
                    });
        } catch (Exception exception) {
            recordOutboxDrainFailure(accountId, exception);
            finishOutboxDrain(accountId);
        }
    }

    private void recordOutboxDrainFailure(String accountId, Exception failure) {
        synchronized (outboxDrains) {
            OutboxDrain drain = outboxDrains.computeIfAbsent(accountId, ignored -> new OutboxDrain());
            if (drain.failure == null) drain.failure = failure;
        }
    }

    private static long nextOutboxRetryAt(int attemptCount) {
        long delay = OUTBOX_RETRY_BASE_DELAY_MS;
        for (int attempt = 1; attempt < attemptCount && delay < OUTBOX_RETRY_MAX_DELAY_MS; attempt++) {
            delay = Math.min(OUTBOX_RETRY_MAX_DELAY_MS, delay * 2);
        }
        return System.currentTimeMillis() + delay;
    }

    private void finishOutboxDrain(String accountId) {
        synchronized (outboxDrains) {
            OutboxDrain drain = outboxDrains.computeIfAbsent(accountId, ignored -> new OutboxDrain());
            if (drain.requested) {
                drain.requested = false;
                databaseExecutor.execute(() -> drainNextOutboxMessage(accountId));
                return;
            }
            drain.running = false;
            Exception failure = drain.failure;
            List<Callback<Void>> callbacks = new ArrayList<>(drain.callbacks);
            drain.callbacks.clear();
            for (Callback<Void> callback : callbacks) {
                if (failure == null) postSuccess(callback, null);
                else postFailure(callback, failure);
            }
        }
    }

    private static final class OutboxDrain {
        private boolean running;
        private boolean requested;
        private Exception failure;
        private final List<Callback<Void>> callbacks = new ArrayList<>();
    }

    public LiveData<List<Models.Friend>> observeFriends(String accountId) {
        String account = required(accountId, "accountId");
        return Transformations.map(
                localStore.database().friendshipDao().observeFriends(account), ChatRepository::toFriends);
    }

    public LiveData<List<Models.Friend>> observeIncomingFriendRequests(String accountId) {
        String account = required(accountId, "accountId");
        return Transformations.map(
                localStore.database().friendshipDao().observeIncomingRequests(account), ChatRepository::toFriends);
    }

    public LiveData<Models.Profile> observeProfile(String accountId) {
        String account = required(accountId, "accountId");
        return Transformations.map(
                localStore.database().profileSnapshotDao().observeForAccount(account),
                row -> row == null ? null : row.toProfile());
    }

    /** Coalesces overlapping foreground/reconnect work and refreshes stale snapshots plus message cursors. */
    public void syncAccount(String accountId, Callback<Void> callback) {
        syncCoordinator.syncAccount(accountId, callback);
    }

    /** Cursor-syncs a single conversation without requiring a full account snapshot refresh. */
    public void syncConversation(String accountId, UUID conversationId, Callback<Void> callback) {
        syncCoordinator.syncConversation(accountId, conversationId, callback);
    }

    /** Fetches and persists the newest bounded encrypted history page. */
    public void loadLatestMessages(String accountId, UUID conversationId, Callback<HistoryPage> callback) {
        syncCoordinator.loadLatestMessages(accountId, conversationId, callback);
    }

    /** Reads the newest bounded local window for immediate display, including while offline. */
    public void readCachedLatestMessages(String accountId, UUID conversationId, int limit,
            Callback<List<Models.WireMessage>> callback) {
        String account = required(accountId, "accountId");
        if (conversationId == null) {
            postFailure(callback, new IllegalArgumentException("conversationId is required."));
            return;
        }
        int pageSize = Math.max(1, Math.min(HISTORY_PAGE_SIZE, limit));
        databaseExecutor.execute(() -> {
            try {
                List<MessageEntity> newestFirst = localStore.database().messageDao()
                        .getLatest(account, conversationId.toString(), pageSize);
                postSuccess(callback, toWireAscending(newestFirst));
            } catch (Exception exception) {
                postFailure(callback, exception);
            }
        });
    }

    /** Fetches one server-authoritative older page, falling back to cached ciphertext when offline. */
    public void loadOlderMessages(
            String accountId, UUID conversationId, long beforeSequence, Callback<HistoryPage> callback) {
        syncCoordinator.loadOlderMessages(accountId, conversationId, beforeSequence, callback);
    }

    /** Reads one page from locally cached ciphertext without making a network request. */
    public void readCachedMessagesBefore(String accountId, UUID conversationId, long beforeSequence,
            int limit, Callback<HistoryPage> callback) {
        String account = required(accountId, "accountId");
        if (conversationId == null || beforeSequence < 1) {
            postFailure(callback, new IllegalArgumentException("A conversation and positive cursor are required."));
            return;
        }
        String conversation = conversationId.toString();
        int pageSize = Math.max(1, Math.min(HISTORY_PAGE_SIZE, limit));
        databaseExecutor.execute(() -> {
            try {
                List<MessageEntity> rows = localStore.database().messageDao()
                        .getBefore(account, conversation, beforeSequence, pageSize);
                ConversationSyncStateEntity state = localStore.database().conversationSyncStateDao()
                        .get(account, conversation);
                boolean complete = state != null && state.historyComplete;
                boolean hasMore = rows.size() >= pageSize || !complete;
                ArrayList<Models.WireMessage> messages = toWireAscending(rows);
                postSuccess(callback, new HistoryPage(messages, hasMore, complete, true, null));
            } catch (Exception exception) {
                postFailure(callback, exception);
            }
        });
    }

    /** Loads a small local context window around a search hit; no history corpus reaches the timeline. */
    public void loadMessageContext(String accountId, UUID conversationId, long sequence,
            Callback<List<Models.WireMessage>> callback) {
        String account = required(accountId, "accountId");
        if (conversationId == null || sequence < 1) {
            postFailure(callback, new IllegalArgumentException("A conversation and positive sequence are required."));
            return;
        }
        String conversation = conversationId.toString();
        databaseExecutor.execute(() -> {
            try {
                var dao = localStore.database().messageDao();
                ArrayList<MessageEntity> context = new ArrayList<>();
                List<MessageEntity> before = dao.getBefore(account, conversation, sequence, SEARCH_CONTEXT_SIZE);
                for (int index = before.size() - 1; index >= 0; index--) context.add(before.get(index));
                MessageEntity selected = dao.getBySequence(account, conversation, sequence);
                if (selected != null) context.add(selected);
                context.addAll(dao.getAfterPage(account, conversation, sequence, SEARCH_CONTEXT_SIZE));
                ArrayList<Models.WireMessage> result = new ArrayList<>(context.size());
                for (MessageEntity row : context) result.add(row.toWireMessage());
                postSuccess(callback, result);
            } catch (Exception exception) {
                postFailure(callback, exception);
            }
        });
    }

    /** Force-refreshes conversation metadata and latest encrypted previews without loading history. */
    public void syncConversations(String accountId, Callback<Void> callback) {
        syncCoordinator.syncConversations(accountId, callback);
    }

    /** Force-refreshes accepted friends and incoming requests, replacing the complete local snapshot. */
    public void syncFriendships(String accountId, Callback<Void> callback) {
        syncCoordinator.syncFriendships(accountId, callback);
    }

    /** Force-refreshes the authenticated user's private profile snapshot. */
    public void syncProfile(String accountId, Callback<Void> callback) {
        syncCoordinator.syncProfile(accountId, callback);
    }

    /** Saves a successful profile mutation into the same account-scoped cache immediately. */
    public void saveOwnProfile(String accountId, Models.Profile profile, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        saveOwnProfile(account, profile, syncCoordinator.generationForAccount(account), callback);
    }

    /** Reserves ordering for a profile GET so an older response cannot overwrite a newer mutation. */
    public long beginProfileSnapshot(String accountId) {
        return syncCoordinator.nextProfileSnapshotVersion(required(accountId, "accountId"));
    }

    /** Captures a request's auth generation so a late response cannot repopulate cache after logout. */
    public long generationForAccount(String accountId) {
        return syncCoordinator.generationForAccount(required(accountId, "accountId"));
    }

    public void saveOwnProfile(
            String accountId, Models.Profile profile, long expectedGeneration, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        saveOwnProfile(account, profile, expectedGeneration,
                syncCoordinator.nextProfileSnapshotVersion(account), callback);
    }

    public void saveOwnProfile(
            String accountId,
            Models.Profile profile,
            long expectedGeneration,
            long expectedSnapshotVersion,
            Callback<Void> callback) {
        String account = required(accountId, "accountId");
        if (profile == null) {
            postFailure(callback, new IllegalArgumentException("profile is required."));
            return;
        }
        databaseExecutor.execute(() -> {
            try {
                if (!syncCoordinator.isGenerationCurrent(account, expectedGeneration)) return;
                if (syncCoordinator.isProfileSnapshotCurrent(account, expectedSnapshotVersion)) {
                    localStore.saveOwnProfile(account, profile, SyncCoordinator.nowIso());
                }
                if (syncCoordinator.isGenerationCurrent(account, expectedGeneration)) postSuccess(callback, null);
            } catch (Exception exception) {
                if (syncCoordinator.isProfileSnapshotCurrent(account, expectedSnapshotVersion)) {
                    postFailure(callback, exception);
                }
            }
        });
    }

    /** Handles WebSocket invalidations; message data is always fetched through the authorized REST cursor. */
    public void handleRealtimeEvent(String accountId, RealtimeSocket.Event event) {
        if (event == null || event.type == null) return;
        if ("friendship.changed".equals(event.type)) {
            syncFriendships(accountId, null);
        } else if ("message.created".equals(event.type) && event.conversationId != null) {
            try {
                syncConversation(accountId, UUID.fromString(event.conversationId), null);
            } catch (IllegalArgumentException ignored) {
                // Ignore malformed invalidation IDs; the server cursor remains authoritative.
            }
        }
    }

    /** Removes all device-local rows for the supplied account, typically during logout/account replacement. */
    public void clearAccount(String accountId, Callback<Void> callback) {
        syncCoordinator.clearAccount(required(accountId, "accountId"), callback);
    }

    ChatLocalStore localStore() {
        return localStore;
    }

    ApiClient api() {
        return api;
    }

    ExecutorService databaseExecutor() {
        return databaseExecutor;
    }

    Handler mainHandler() {
        return mainHandler;
    }

    @Override
    public void close() {
        databaseExecutor.shutdown();
    }

    private static void publishConversations(
            MediatorLiveData<List<Models.Conversation>> output,
            List<ConversationEntity> rows,
            Map<String, MessageEntity> latestMessages) {
        ArrayList<Models.Conversation> conversations = new ArrayList<>(rows.size());
        for (ConversationEntity row : rows) {
            MessageEntity latest = latestMessages.get(row.conversationId);
            if (latest != null && latest.sequenceNumber != row.latestSequence) latest = null;
            conversations.add(row.toConversation(latest == null ? null : latest.toWireMessage()));
        }
        output.setValue(conversations);
    }

    private static List<Models.Friend> toFriends(List<FriendshipEntity> rows) {
        ArrayList<Models.Friend> friends = new ArrayList<>();
        if (rows != null) for (FriendshipEntity row : rows) friends.add(row.toFriend());
        return friends;
    }

    private static ArrayList<Models.WireMessage> toWireAscending(List<MessageEntity> newestFirst) {
        ArrayList<Models.WireMessage> messages = new ArrayList<>(newestFirst.size());
        for (int index = newestFirst.size() - 1; index >= 0; index--) {
            messages.add(newestFirst.get(index).toWireMessage());
        }
        return messages;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }

    private static String requiredId(UUID value, String field) {
        if (value == null) throw new IllegalArgumentException(field + " is required.");
        return value.toString();
    }

    private <T> void postSuccess(Callback<T> callback, T value) {
        if (callback != null) mainHandler.post(() -> callback.onSuccess(value));
    }

    private void postFailure(Callback<?> callback, Exception failure) {
        if (callback != null) mainHandler.post(() -> callback.onFailure(failure));
    }
}
