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
import com.chatapp.android.data.local.AttachmentUploadEntity;
import com.chatapp.android.data.local.MessageRecallEntity;
import com.chatapp.android.data.local.ProfileSnapshotEntity;
import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.notifications.NotificationRenderer;
import com.chatapp.android.realtime.RealtimeSocket;

import java.util.ArrayList;
import java.util.HashSet;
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

    public interface Callback<T> {
        void onSuccess(T value);

        void onFailure(Exception failure);
    }

    public interface ProgressCallback {
        void onProgress(int completed, int total);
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
    // These sets are only accessed by databaseExecutor.
    private final Set<String> preparedOutboxAccounts = new HashSet<>();
    private final Set<String> inFlightOutboxMessages = new HashSet<>();
    private final Set<String> inFlightReadCursors = new HashSet<>();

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

    public LiveData<List<Models.Conversation>> observeVisibleConversations(String accountId) {
        return Transformations.map(observeConversations(accountId), rows -> {
            List<Models.Conversation> visible = new ArrayList<>(rows.size());
            for (Models.Conversation row : rows) {
                if (!row.settings.hidesSequence(row.latestSequence)) visible.add(row);
            }
            return visible;
        });
    }

    public void updateConversationSettings(String accountId, UUID conversationId, Boolean muted,
            Long clearThroughSequence, Callback<Models.ConversationSettings> callback) {
        String account = required(accountId, "accountId");
        String conversation = requiredId(conversationId, "conversationId");
        long generation = syncCoordinator.generationForAccount(account);
        api.updateConversationSettings(conversationId, account, muted, clearThroughSequence, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.ConversationSettings settings) {
                if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                databaseExecutor.execute(() -> {
                    try {
                        if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                        Models.ConversationSettings saved = localStore.saveConversationSettings(account, conversation, settings);
                        if (saved.notificationsMuted() || clearThroughSequence != null) {
                            NotificationRenderer.cancelConversation(appContext, conversationId, saved.notificationsMuted()
                                    ? Long.MAX_VALUE : saved.clearedThroughSequence());
                        }
                        postSuccess(callback, saved);
                    } catch (Exception failure) {
                        syncConversations(account, null);
                        postFailure(callback, failure);
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (syncCoordinator.isGenerationCurrent(account, generation)) postFailure(callback, failure);
            }
        });
    }

    public void markConversationRead(String accountId, UUID conversationId, long sequence, boolean syncNow) {
        String account = required(accountId, "accountId");
        String conversation = requiredId(conversationId, "conversationId");
        if (sequence <= 0) return;
        long generation = syncCoordinator.generationForAccount(account);
        databaseExecutor.execute(() -> {
            if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
            int queued = localStore.database().conversationDao().queueRead(account, conversation, sequence);
            if (queued > 0 && syncNow) sendQueuedRead(account, conversation, generation);
        });
    }

    public void retryConversationReads(String accountId) {
        String account = required(accountId, "accountId");
        long generation = syncCoordinator.generationForAccount(account);
        databaseExecutor.execute(() -> {
            if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
            for (ConversationEntity row : localStore.database().conversationDao().pendingReads(account)) {
                sendQueuedRead(account, row.conversationId, generation);
            }
        });
    }

    /** Called by databaseExecutor. In-flight writes are ordered per account and conversation. */
    private void sendQueuedRead(String account, String conversation, long generation) {
        if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
        ConversationEntity row = localStore.database().conversationDao().get(account, conversation);
        if (row == null || row.pendingReadThroughSequence <= row.acknowledgedReadThroughSequence()) return;
        String requestKey = account + ":" + conversation + ":" + generation;
        if (!inFlightReadCursors.add(requestKey)) return;
        long through = row.pendingReadThroughSequence;
        mainHandler.post(() -> {
            if (!syncCoordinator.isGenerationCurrent(account, generation)) {
                databaseExecutor.execute(() -> inFlightReadCursors.remove(requestKey));
                return;
            }
            api.markConversationRead(UUID.fromString(conversation), account, through, new ApiClient.Callback<>() {
                @Override public void onSuccess(Models.ConversationSettings settings) {
                    databaseExecutor.execute(() -> {
                        inFlightReadCursors.remove(requestKey);
                        if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                        Models.ConversationSettings saved = localStore.saveConversationSettings(account, conversation, settings);
                        if (saved.readThroughSequence() >= through) {
                            sendQueuedRead(account, conversation, generation);
                            syncCoordinator.syncConversations(account, null);
                        }
                    });
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    databaseExecutor.execute(() -> inFlightReadCursors.remove(requestKey));
                }
            });
        });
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

    public LiveData<List<Models.MessageRecall>> observeMessageRecalls(String accountId, UUID conversationId) {
        String account = required(accountId, "accountId");
        String conversation = requiredId(conversationId, "conversationId");
        return Transformations.map(localStore.database().messageRecallDao().observe(account, conversation), rows -> {
            List<Models.MessageRecall> result = new ArrayList<>();
            if (rows != null) for (MessageRecallEntity row : rows) result.add(row.toModel());
            return result;
        });
    }

    public void recallMessage(String accountId, UUID conversationId, UUID messageId, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        String conversation = requiredId(conversationId, "conversationId");
        long generation = syncCoordinator.generationForAccount(account);
        api.recallMessage(conversationId, messageId, account, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.MessageRecall recall) {
                if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                if (recall == null || !messageId.equals(recall.messageId())) {
                    postFailure(callback, new IllegalStateException("Unexpected message recall acknowledgment."));
                    return;
                }
                databaseExecutor.execute(() -> {
                    try {
                        if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                        localStore.recordMessageRecall(account, conversation, recall);
                        postSuccess(callback, null);
                    } catch (Exception failure) {
                        postFailure(callback, failure);
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (syncCoordinator.isGenerationCurrent(account, generation)) postFailure(callback, failure);
            }
        });
    }

    /** Observes encrypted local text packets that have not yet received a server ACK. */
    public LiveData<List<MessageOutboxEntity>> observeOutbox(String accountId, UUID conversationId) {
        return localStore.database().messageOutboxDao().observeConversation(
                required(accountId, "accountId"), requiredId(conversationId, "conversationId"));
    }

    public LiveData<List<AttachmentUploadEntity>> observeAttachmentUploads(String account, UUID conversationId) {
        return localStore.database().attachmentUploadDao().observeConversation(account, conversationId.toString());
    }

    public void recordAttachmentUpload(AttachmentUploadEntity row, Callback<Void> callback) {
        long generation = syncCoordinator.generationForAccount(row.accountId);
        databaseExecutor.execute(() -> {
            try {
                if (!syncCoordinator.isGenerationCurrent(row.accountId, generation)) {
                    throw new IllegalStateException("Attachment upload belongs to an expired account session.");
                }
                localStore.database().attachmentUploadDao().insert(row);
                postSuccess(callback, null);
            } catch (Exception failure) {
                postFailure(callback, failure);
            }
        });
    }

    public void acknowledgeAttachmentUpload(AttachmentUploadEntity row, Models.WireMessage message, Callback<Void> callback) {
        long generation = syncCoordinator.generationForAccount(row.accountId);
        databaseExecutor.execute(() -> {
            try {
                if (!syncCoordinator.isGenerationCurrent(row.accountId, generation)) return;
                localStore.acknowledgeOutboxMessage(row.accountId, row.conversationId, row.clientMessageId, message);
                postSuccess(callback, null);
            } catch (Exception failure) {
                postFailure(callback, failure);
            }
        });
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
                prepareOutboxAccount(account);
                MessageOutboxEntity existing = localStore.database().messageOutboxDao()
                        .get(account, row.clientMessageId);
                if (existing == null) localStore.database().messageOutboxDao().insert(row);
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
                prepareOutboxAccount(account);
                localStore.database().messageOutboxDao().resetForManualRetry(account, messageId);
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

    /** Stops jobs from older versions and preserves their unsent packets as failed. */
    public void disableOutboxRecovery(String accountId) {
        String account = required(accountId, "accountId");
        OutboxJobScheduler.cancel(appContext, account);
        databaseExecutor.execute(() -> {
            try {
                prepareOutboxAccount(account);
            } catch (Exception ignored) {
                // Sending checks again and reports any database error to the caller.
            }
        });
    }

    public void cancelOutboxRecovery(String accountId) {
        OutboxJobScheduler.cancel(appContext, required(accountId, "accountId"));
    }

    private void prepareOutboxAccount(String accountId) {
        if (preparedOutboxAccounts.contains(accountId)) return;
        localStore.database().messageOutboxDao().markInterruptedAsFailed(accountId);
        preparedOutboxAccounts.add(accountId);
    }

    /** Attempts only the packet explicitly selected by the user; it is never auto-retried. */
    public void sendOutboxMessage(String accountId, UUID clientMessageId, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        String messageId = requiredId(clientMessageId, "clientMessageId");
        databaseExecutor.execute(() -> {
            String requestKey = account + ":" + messageId;
            boolean started = false;
            try {
                prepareOutboxAccount(account);
                MessageOutboxEntity row = localStore.database().messageOutboxDao().get(account, messageId);
                if (row == null) throw new IllegalStateException("Message is no longer available.");
                if (inFlightOutboxMessages.contains(requestKey)) {
                    throw new IllegalStateException("Message is already being sent.");
                }
                com.chatapp.android.model.Session active = api.currentSessionOrNull();
                if (active == null || !account.equals(active.userId().toString())) {
                    ApiClient.ApiFailure failure = new ApiClient.ApiFailure(
                            0, "ACCOUNT_SESSION_CHANGED", "Tài khoản đã thay đổi.");
                    markOutboxSendFailed(account, messageId, failure);
                    throw failure;
                }
                inFlightOutboxMessages.add(requestKey);
                started = true;
                localStore.database().messageOutboxDao().markSending(account, messageId, System.currentTimeMillis());
                api.sendOutboxMessage(account, UUID.fromString(row.conversationId), row.toPacket(),
                        new ApiClient.Callback<>() {
                            @Override public void onSuccess(Models.WireMessage message) {
                                databaseExecutor.execute(() -> {
                                    try {
                                        localStore.acknowledgeOutboxMessage(account, row.conversationId, messageId, message);
                                        postSuccess(callback, null);
                                    } catch (Exception failure) {
                                        markOutboxSendFailed(account, messageId, failure);
                                        postFailure(callback, failure);
                                    } finally {
                                        inFlightOutboxMessages.remove(requestKey);
                                    }
                                });
                            }

                            @Override public void onFailure(ApiClient.ApiFailure failure) {
                                databaseExecutor.execute(() -> {
                                    try {
                                        markOutboxSendFailed(account, messageId, failure);
                                        postFailure(callback, failure);
                                    } finally {
                                        inFlightOutboxMessages.remove(requestKey);
                                    }
                                });
                            }
                        });
            } catch (Exception failure) {
                if (started) {
                    inFlightOutboxMessages.remove(requestKey);
                    markOutboxSendFailed(account, messageId, failure);
                }
                postFailure(callback, failure);
            }
        });
    }

    private void markOutboxSendFailed(String accountId, String messageId, Exception failure) {
        String code = failure instanceof ApiClient.ApiFailure apiFailure ? apiFailure.code() : "SEND_FAILED";
        boolean staleKey = "CHAT_KEY_CHANGED".equals(code) || "CHAT_NONCE_NOT_RESERVED".equals(code)
                || "CONVERSATION_KEYS_NOT_READY".equals(code);
        try {
            localStore.database().messageOutboxDao().updateStateAndRetryAt(accountId, messageId,
                    staleKey ? MessageOutboxEntity.WAITING_FOR_KEY_REFRESH : MessageOutboxEntity.FAILED, code, 0L);
        } catch (RuntimeException exception) {
            android.util.Log.w("ChatRepository", "Could not update the unsent message state.");
        }
    }

    public LiveData<List<Models.Friend>> observeFriends(String accountId) {
        String account = required(accountId, "accountId");
        return Transformations.map(
                localStore.database().friendshipDao().observeFriends(account), ChatRepository::toFriends);
    }

    public void removeFriend(String accountId, UUID friendId, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        String friend = requiredId(friendId, "friendId");
        long generation = syncCoordinator.generationForAccount(account);
        api.removeFriend(friendId, account, new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                syncCoordinator.nextFriendshipSnapshotVersion(account);
                databaseExecutor.execute(() -> {
                    try {
                        if (!syncCoordinator.isGenerationCurrent(account, generation)) return;
                        localStore.database().friendshipDao().deleteAccepted(account, friend);
                        postSuccess(callback, null);
                    } catch (Exception failure) {
                        postFailure(callback, failure);
                    } finally {
                        if (syncCoordinator.isGenerationCurrent(account, generation)) syncFriendships(account, null);
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (syncCoordinator.isGenerationCurrent(account, generation)) postFailure(callback, failure);
            }
        });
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

    /** Downloads and persists every encrypted history page as part of a device handoff. */
    public void restoreDeviceSwitchPreviews(String accountId, Models.DeviceSwitchManifest manifest,
            ProgressCallback progress, Callback<List<Models.DownloadedConversationHistory>> callback) {
        syncCoordinator.restoreDeviceSwitchPreviews(accountId, manifest, progress, callback);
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

    /** Forces a refresh and returns the saved snapshot, or null if superseded by a newer request. */
    public void syncConversations(String accountId, Callback<List<Models.Conversation>> callback) {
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
        } else if ("conversation.settings.changed".equals(event.type)) {
            syncConversations(accountId, null);
        } else if ("message.recalled".equals(event.type) && event.conversationId != null) {
            try {
                syncCoordinator.syncMessageRecalls(required(accountId, "accountId"), UUID.fromString(event.conversationId));
                syncConversations(accountId, null);
            } catch (IllegalArgumentException ignored) {
                // Reconnect still reconciles through the persisted recall cursor.
            }
        } else if ("message.created".equals(event.type) && event.conversationId != null) {
            try {
                UUID conversationId = UUID.fromString(event.conversationId);
                // A first message can create a direct conversation while the recipient is offline.
                // Refresh metadata first so the new chat appears before its encrypted page is saved.
                syncConversations(accountId, new Callback<>() {
                    @Override public void onSuccess(List<Models.Conversation> ignored) {
                        syncConversation(accountId, conversationId, null);
                    }

                    @Override public void onFailure(Exception failure) {
                        syncConversation(accountId, conversationId, null);
                    }
                });
            } catch (IllegalArgumentException ignored) {
                // Ignore malformed invalidation IDs; the server cursor remains authoritative.
            }
        }
    }

    /** Removes all device-local rows for the supplied account, typically during logout/account replacement. */
    public void clearAccount(String accountId, Callback<Void> callback) {
        syncCoordinator.clearAccount(required(accountId, "accountId"), callback);
    }

    public void clearOutbox(String accountId, Callback<Void> callback) {
        String account = required(accountId, "accountId");
        databaseExecutor.execute(() -> {
            try {
                localStore.clearOutbox(account);
                mainHandler.post(() -> callback.onSuccess(null));
            } catch (Exception exception) {
                mainHandler.post(() -> callback.onFailure(exception));
            }
        });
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
            if (latest != null && (latest.sequenceNumber != row.latestSequence
                    || row.settings().hidesSequence(latest.sequenceNumber))) latest = null;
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
