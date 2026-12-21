package com.chatapp.android.data;

import android.os.Handler;

import com.chatapp.android.data.local.ChatLocalStore;
import com.chatapp.android.data.local.ConversationSyncStateEntity;
import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;

/** Serializes cache sync state transitions while using REST as the authorized source of new wire records. */
final class SyncCoordinator {
    private static final int DELTA_PAGE_SIZE = 100;
    static final int HISTORY_PAGE_SIZE = 20;
    private static final long SNAPSHOT_FRESHNESS_MILLIS = 30_000L;

    private final ApiClient api;
    private final ChatLocalStore localStore;
    private final ExecutorService databaseExecutor;
    private final Handler mainHandler;
    private final Map<String, List<ChatRepository.Callback<Void>>> accountSyncWaiters = new LinkedHashMap<>();
    private final Map<String, List<ChatRepository.Callback<Void>>> conversationSyncWaiters = new LinkedHashMap<>();
    private final Map<String, List<ChatRepository.Callback<ChatRepository.HistoryPage>>> historyWaiters = new LinkedHashMap<>();
    private final Map<String, List<ChatRepository.Callback<Void>>> friendshipSyncWaiters = new LinkedHashMap<>();
    private final Map<String, Long> accountSyncGenerations = new LinkedHashMap<>();
    private final Map<String, Long> conversationSyncGenerations = new LinkedHashMap<>();
    private final Map<String, Long> recallSyncGenerations = new LinkedHashMap<>();
    private final Set<String> recallSyncNeedsAnotherPass = new HashSet<>();
    private final Map<String, Long> historyGenerations = new LinkedHashMap<>();
    private final Map<String, Long> friendshipSyncGenerations = new LinkedHashMap<>();
    private final Map<String, Long> lastSnapshotRefreshMillis = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> accountGenerations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> conversationSnapshotVersions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> friendshipSnapshotVersions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> profileSnapshotVersions = new ConcurrentHashMap<>();
    private final Set<String> friendshipSyncNeedsAnotherPass = new HashSet<>();

    SyncCoordinator(ApiClient api, ChatLocalStore localStore, ExecutorService databaseExecutor, Handler mainHandler) {
        this.api = api;
        this.localStore = localStore;
        this.databaseExecutor = databaseExecutor;
        this.mainHandler = mainHandler;
    }

    void restoreDeviceSwitchPreviews(String accountId, Models.DeviceSwitchManifest manifest,
            ChatRepository.ProgressCallback progress,
            ChatRepository.Callback<List<Models.DownloadedConversationHistory>> callback) {
        final String account;
        try {
            account = required(accountId, "accountId");
        } catch (Exception exception) {
            mainHandler.post(() -> callback.onFailure(exception));
            return;
        }
        api.conversations(new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.Conversation> conversations) {
                databaseExecutor.execute(() -> {
                    try {
                        localStore.replaceConversationSnapshot(account, conversations, nowIso());
                        int previewCount = 0;
                        for (Models.ConversationHistoryExpectation item : manifest.conversations) {
                            if (item.messageCount > 0) previewCount++;
                        }
                        final int totalPreviews = previewCount;
                        mainHandler.post(() -> restoreSwitchLatestPreview(
                                account, manifest.conversations, 0, new ArrayList<>(), 0,
                                totalPreviews, progress, callback));
                    } catch (Exception exception) {
                        mainHandler.post(() -> callback.onFailure(exception));
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                callback.onFailure(failure);
            }
        });
    }

    private void restoreSwitchLatestPreview(
            String account,
            List<Models.ConversationHistoryExpectation> conversations,
            int index,
            List<Models.DownloadedConversationHistory> proofs,
            int completedPreviews,
            int totalPreviews,
            ChatRepository.ProgressCallback progress,
            ChatRepository.Callback<List<Models.DownloadedConversationHistory>> callback) {
        if (index >= conversations.size()) {
            callback.onSuccess(List.copyOf(proofs));
            return;
        }
        Models.ConversationHistoryExpectation expected = conversations.get(index);
        if (expected.messageCount == 0 || expected.lastSequence == 0) {
            proofs.add(new Models.DownloadedConversationHistory(expected.conversationId, 0, 0, false));
            if (progress != null) progress.onProgress(completedPreviews, totalPreviews);
            restoreSwitchLatestPreview(account, conversations, index + 1, proofs,
                    completedPreviews, totalPreviews, progress, callback);
            return;
        }
        api.latestEncryptedMessages(expected.conversationId, 1, new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.WireMessage> page) {
                List<Models.WireMessage> latest = page == null ? List.of() : List.copyOf(page);
                if (latest.isEmpty()) {
                    callback.onFailure(new ApiClient.ApiFailure(0, "DEVICE_SWITCH_PREVIEW_MISSING",
                            "Không tải được tin nhắn gần nhất của một cuộc trò chuyện."));
                    return;
                }
                databaseExecutor.execute(() -> {
                    try {
                        localStore.persistHistoryPage(account, expected.conversationId.toString(),
                                latest, false, nowIso());
                        long lastSequence = maxSequence(latest);
                        Models.DownloadedConversationHistory proof = new Models.DownloadedConversationHistory(
                                expected.conversationId, latest.size(), lastSequence, false);
                        mainHandler.post(() -> {
                            proofs.add(proof);
                            int completed = completedPreviews + 1;
                            if (progress != null) progress.onProgress(completed, totalPreviews);
                            restoreSwitchLatestPreview(account, conversations, index + 1, proofs,
                                    completed, totalPreviews, progress, callback);
                        });
                    } catch (Exception exception) {
                        mainHandler.post(() -> callback.onFailure(new ApiClient.ApiFailure(0,
                                "DEVICE_SWITCH_PREVIEW_SAVE_FAILED",
                                "Không thể lưu tin nhắn gần nhất vào thiết bị mới.")));
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                callback.onFailure(failure);
            }
        });
    }

    void syncAccount(String accountId, ChatRepository.Callback<Void> callback) {
        final String account;
        try {
            account = required(accountId, "accountId");
        } catch (Exception exception) {
            complete(callback, exception);
            return;
        }
        mainHandler.post(() -> {
            List<ChatRepository.Callback<Void>> existing = accountSyncWaiters.get(account);
            long generation = generationForAccount(account);
            if (existing != null && accountSyncGenerations.getOrDefault(account, -1L) == generation) {
                addCallback(existing, callback);
                return;
            }
            List<ChatRepository.Callback<Void>> waiters = new ArrayList<>();
            addCallback(waiters, callback);
            accountSyncWaiters.put(account, waiters);
            accountSyncGenerations.put(account, generation);
            if (isSnapshotFresh(account)) {
                finishAccountSync(account, generation, null);
            } else {
                refreshAllSnapshots(account, generation, failure -> {
                    if (!isGenerationCurrent(account, generation)) return;
                    if (failure == null) lastSnapshotRefreshMillis.put(account, System.currentTimeMillis());
                    finishAccountSync(account, generation, failure);
                });
            }
        });
    }

    void syncConversation(String accountId, UUID conversationId, ChatRepository.Callback<Void> callback) {
        final String account;
        final String conversation;
        try {
            account = required(accountId, "accountId");
            conversation = requiredId(conversationId, "conversationId");
        } catch (Exception exception) {
            complete(callback, exception);
            return;
        }
        mainHandler.post(() -> {
            long generation = generationForAccount(account);
            syncRecallsOnMain(account, conversation, generation);
            syncConversationOnMain(account, conversation, generation, callback);
        });
    }

    void syncMessageRecalls(String account, UUID conversationId) {
        mainHandler.post(() -> syncRecallsOnMain(account, conversationId.toString(), generationForAccount(account)));
    }

    private void syncRecallsOnMain(String account, String conversation, long generation) {
        if (!isGenerationCurrent(account, generation)) return;
        String scope = key(account, conversation);
        if (recallSyncGenerations.getOrDefault(scope, -1L) == generation) {
            recallSyncNeedsAnotherPass.add(scope);
            return;
        }
        recallSyncGenerations.put(scope, generation);
        databaseExecutor.execute(() -> {
            try {
                if (!isGenerationCurrent(account, generation)) return;
                long cursor = localStore.database().messageRecallDao().cursor(account, conversation);
                mainHandler.post(() -> fetchRecallPage(account, conversation, generation, cursor));
            } catch (Exception failure) {
                mainHandler.post(() -> finishRecallSync(account, conversation, generation));
            }
        });
    }

    private void fetchRecallPage(String account, String conversation, long generation, long cursor) {
        if (!isGenerationCurrent(account, generation)) return;
        api.messageRecallsAfter(UUID.fromString(conversation), cursor, account, new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.MessageRecall> page) {
                if (!isGenerationCurrent(account, generation)) return;
                if (page == null || page.isEmpty() || page.get(page.size() - 1).sequence() <= cursor) {
                    finishRecallSync(account, conversation, generation);
                    return;
                }
                long next = page.get(page.size() - 1).sequence();
                databaseExecutor.execute(() -> {
                    try {
                        if (!isGenerationCurrent(account, generation)) return;
                        localStore.persistRecallPage(account, conversation, page);
                        mainHandler.post(() -> {
                            if (page.size() >= DELTA_PAGE_SIZE) fetchRecallPage(account, conversation, generation, next);
                            else finishRecallSync(account, conversation, generation);
                        });
                    } catch (Exception failure) {
                        mainHandler.post(() -> finishRecallSync(account, conversation, generation));
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                finishRecallSync(account, conversation, generation);
            }
        });
    }

    private void finishRecallSync(String account, String conversation, long generation) {
        String scope = key(account, conversation);
        if (recallSyncGenerations.getOrDefault(scope, -1L) != generation) return;
        recallSyncGenerations.remove(scope);
        if (recallSyncNeedsAnotherPass.remove(scope)) syncRecallsOnMain(account, conversation, generation);
    }

    void loadLatestMessages(
            String accountId, UUID conversationId, ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
        final String account;
        final String conversation;
        try {
            account = required(accountId, "accountId");
            conversation = requiredId(conversationId, "conversationId");
        } catch (Exception exception) {
            completeHistory(callback, null, exception);
            return;
        }
        loadHistoryPage(account, conversation, null, true, callback);
    }

    void loadOlderMessages(String accountId, UUID conversationId, long beforeSequence,
            ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
        final String account;
        final String conversation;
        try {
            account = required(accountId, "accountId");
            conversation = requiredId(conversationId, "conversationId");
            if (beforeSequence < 1) throw new IllegalArgumentException("beforeSequence must be positive.");
        } catch (Exception exception) {
            completeHistory(callback, null, exception);
            return;
        }
        loadHistoryPage(account, conversation, beforeSequence, false, callback);
    }

    private void loadHistoryPage(String account, String conversation, Long beforeSequence, boolean latest,
            ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
        mainHandler.post(() -> {
            long generation = generationForAccount(account);
            String requestKey = key(account, conversation) + (latest ? ":latest" : ":before:" + beforeSequence);
            List<ChatRepository.Callback<ChatRepository.HistoryPage>> existing = historyWaiters.get(requestKey);
            if (existing != null && historyGenerations.getOrDefault(requestKey, -1L) == generation) {
                addHistoryCallback(existing, callback);
                return;
            }
            List<ChatRepository.Callback<ChatRepository.HistoryPage>> waiters = new ArrayList<>();
            addHistoryCallback(waiters, callback);
            historyWaiters.put(requestKey, waiters);
            historyGenerations.put(requestKey, generation);
            ApiClient.Callback<List<Models.WireMessage>> apiCallback = new ApiClient.Callback<>() {
                @Override public void onSuccess(List<Models.WireMessage> page) {
                    if (!isGenerationCurrent(account, generation)) return;
                    List<Models.WireMessage> safePage = page == null ? List.of() : List.copyOf(page);
                    boolean complete = safePage.size() < HISTORY_PAGE_SIZE;
                    databaseExecutor.execute(() -> {
                        try {
                            if (!isGenerationCurrent(account, generation)) return;
                            List<Models.WireMessage> visible =
                                    localStore.persistHistoryPage(account, conversation, safePage, complete, nowIso());
                            ChatRepository.HistoryPage result = new ChatRepository.HistoryPage(
                                    visible, visible.size() >= HISTORY_PAGE_SIZE, complete, false, null);
                            mainHandler.post(() -> finishHistory(requestKey, generation, result, null));
                        } catch (Exception exception) {
                            mainHandler.post(() -> finishHistory(requestKey, generation, null, exception));
                        }
                    });
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (!isGenerationCurrent(account, generation)) return;
                    if (latest) {
                        finishHistory(requestKey, generation, null, failure);
                        return;
                    }
                    databaseExecutor.execute(() -> {
                        try {
                            if (!isGenerationCurrent(account, generation)) return;
                            List<com.chatapp.android.data.local.MessageEntity> rows = localStore.database()
                                    .messageDao().getBefore(account, conversation, beforeSequence, HISTORY_PAGE_SIZE);
                            ConversationSyncStateEntity state = localStore.database().conversationSyncStateDao()
                                    .get(account, conversation);
                            ArrayList<Models.WireMessage> cached = new ArrayList<>(rows.size());
                            for (int index = rows.size() - 1; index >= 0; index--) {
                                cached.add(rows.get(index).toWireMessage());
                            }
                            boolean complete = state != null && state.historyComplete;
                            boolean more = cached.size() >= HISTORY_PAGE_SIZE || !complete;
                            ChatRepository.HistoryPage result = new ChatRepository.HistoryPage(
                                    cached, more, complete, true, failure);
                            mainHandler.post(() -> finishHistory(requestKey, generation, result, null));
                        } catch (Exception exception) {
                            mainHandler.post(() -> finishHistory(requestKey, generation, null, exception));
                        }
                    });
                }
            };
            if (latest) api.latestMessages(UUID.fromString(conversation), HISTORY_PAGE_SIZE, apiCallback);
            else api.messagesBefore(UUID.fromString(conversation), beforeSequence, HISTORY_PAGE_SIZE, apiCallback);
        });
    }

    /** Refreshes chat metadata and encrypted latest-message previews without backfilling history. */
    void syncConversations(String accountId, ChatRepository.Callback<List<Models.Conversation>> callback) {
        final String account;
        try {
            account = required(accountId, "accountId");
        } catch (Exception exception) {
            if (callback != null) mainHandler.post(() -> callback.onFailure(exception));
            return;
        }
        mainHandler.post(() -> {
            long generation = generationForAccount(account);
            long snapshotVersion = nextConversationSnapshotVersion(account);
            api.conversations(account, new ApiClient.Callback<>() {
                @Override public void onSuccess(List<Models.Conversation> conversations) {
                    if (!isGenerationCurrent(account, generation)) return;
                    databaseExecutor.execute(() -> {
                        try {
                            if (!isGenerationCurrent(account, generation)) return;
                            if (isSnapshotVersionCurrent(conversationSnapshotVersions, account, snapshotVersion)) {
                                localStore.replaceConversationSnapshot(account, conversations, nowIso());
                            }
                            finishConversationSnapshot(account, generation, snapshotVersion, callback, conversations, null);
                        } catch (Exception exception) {
                            finishConversationSnapshot(account, generation, snapshotVersion, callback, null, exception);
                        }
                    });
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    finishConversationSnapshot(account, generation, snapshotVersion, callback, null, failure);
                }
            });
        });
    }

    private void finishConversationSnapshot(String account, long generation, long snapshotVersion,
            ChatRepository.Callback<List<Models.Conversation>> callback, List<Models.Conversation> conversations,
            Exception failure) {
        if (callback == null) return;
        mainHandler.post(() -> {
            if (!isGenerationCurrent(account, generation)) return;
            if (!isSnapshotVersionCurrent(conversationSnapshotVersions, account, snapshotVersion)) {
                callback.onSuccess(null);
            } else if (failure != null) {
                callback.onFailure(failure);
            } else {
                callback.onSuccess(conversations);
            }
        });
    }

    /** Force-refreshes accepted friends and incoming requests as one authoritative snapshot. */
    void syncFriendships(String accountId, ChatRepository.Callback<Void> callback) {
        final String account;
        try {
            account = required(accountId, "accountId");
        } catch (Exception exception) {
            complete(callback, exception);
            return;
        }
        mainHandler.post(() -> {
            long generation = generationForAccount(account);
            List<ChatRepository.Callback<Void>> existing = friendshipSyncWaiters.get(account);
            if (existing != null && friendshipSyncGenerations.getOrDefault(account, -1L) == generation) {
                addCallback(existing, callback);
                friendshipSyncNeedsAnotherPass.add(account);
                return;
            }
            List<ChatRepository.Callback<Void>> waiters = new ArrayList<>();
            addCallback(waiters, callback);
            friendshipSyncWaiters.put(account, waiters);
            friendshipSyncGenerations.put(account, generation);
            long snapshotVersion = nextFriendshipSnapshotVersion(account);
            refreshFriendships(account, generation, snapshotVersion,
                    failure -> finishFriendships(account, generation, failure));
        });
    }

    /** Force-refreshes the authenticated profile and persists it under its account ID. */
    void syncProfile(String accountId, ChatRepository.Callback<Void> callback) {
        final String account;
        try {
            account = required(accountId, "accountId");
        } catch (Exception exception) {
            complete(callback, exception);
            return;
        }
        mainHandler.post(() -> {
            long generation = generationForAccount(account);
            long snapshotVersion = nextProfileSnapshotVersion(account);
            api.profile(new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.Profile profile) {
                if (!isGenerationCurrent(account, generation)) return;
                databaseExecutor.execute(() -> {
                    try {
                        if (!isGenerationCurrent(account, generation)) return;
                        if (isProfileSnapshotCurrent(account, snapshotVersion)) {
                            localStore.saveOwnProfile(account, profile, nowIso());
                        }
                        completeIfCurrent(account, generation, callback, null);
                    } catch (Exception exception) {
                        completeIfCurrent(account, generation, callback,
                                isProfileSnapshotCurrent(account, snapshotVersion) ? exception : null);
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (isProfileSnapshotCurrent(account, snapshotVersion)) {
                    completeIfCurrent(account, generation, callback, failure);
                } else {
                    completeIfCurrent(account, generation, callback, null);
                }
            }
            });
        });
    }

    private void refreshAllSnapshots(String account, long generation, Completion completion) {
        if (!isGenerationCurrent(account, generation)) return;
        SnapshotAggregate aggregate = new SnapshotAggregate(3, completion);
        long conversationVersion = nextConversationSnapshotVersion(account);
        long profileVersion = nextProfileSnapshotVersion(account);
        long friendshipVersion = nextFriendshipSnapshotVersion(account);
        api.conversations(new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.Conversation> value) {
                if (!isGenerationCurrent(account, generation)) return;
                databaseExecutor.execute(() -> {
                    try {
                        if (!isGenerationCurrent(account, generation)) return;
                        if (isSnapshotVersionCurrent(
                                conversationSnapshotVersions, account, conversationVersion)) {
                            localStore.replaceConversationSnapshot(account, value, nowIso());
                        }
                        aggregate.done(null);
                    } catch (Exception exception) {
                        aggregate.done(isSnapshotVersionCurrent(
                                conversationSnapshotVersions, account, conversationVersion)
                                ? exception : null);
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (isGenerationCurrent(account, generation)) {
                    aggregate.done(isSnapshotVersionCurrent(
                            conversationSnapshotVersions, account, conversationVersion) ? failure : null);
                }
            }
        });
        api.profile(new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.Profile value) {
                if (!isGenerationCurrent(account, generation)) return;
                databaseExecutor.execute(() -> {
                    try {
                        if (!isGenerationCurrent(account, generation)) return;
                        if (isProfileSnapshotCurrent(account, profileVersion)) {
                            localStore.saveOwnProfile(account, value, nowIso());
                        }
                        aggregate.done(null);
                    } catch (Exception exception) {
                        aggregate.done(isProfileSnapshotCurrent(account, profileVersion) ? exception : null);
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (isGenerationCurrent(account, generation)) {
                    aggregate.done(isProfileSnapshotCurrent(account, profileVersion) ? failure : null);
                }
            }
        });
        fetchFriendSnapshots(account, generation, friendshipVersion, aggregate);
    }

    private void fetchFriendSnapshots(
            String account, long generation, long snapshotVersion, SnapshotAggregate aggregate) {
        loadFriendSnapshot(account, generation, snapshotVersion, aggregate::done);
    }

    private void refreshFriendships(
            String account, long generation, long snapshotVersion, Completion completion) {
        loadFriendSnapshot(account, generation, snapshotVersion, completion);
    }

    private void loadFriendSnapshot(
            String account, long generation, long snapshotVersion, Completion completion) {
        if (!isGenerationCurrent(account, generation)) return;
        final List<Models.Friend>[] accepted = new List[] {null};
        final List<Models.Friend>[] incoming = new List[] {null};
        final int[] remaining = {2};
        final Exception[] failure = {null};
        ApiClient.Callback<List<Models.Friend>> acceptedCallback = new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.Friend> value) {
                if (!isGenerationCurrent(account, generation)) return;
                accepted[0] = value;
                friendSnapshotRequestDone(account, generation, snapshotVersion,
                        accepted, incoming, remaining, failure, completion);
            }
            @Override public void onFailure(ApiClient.ApiFailure apiFailure) {
                if (!isGenerationCurrent(account, generation)) return;
                if (failure[0] == null) failure[0] = apiFailure;
                friendSnapshotRequestDone(account, generation, snapshotVersion,
                        accepted, incoming, remaining, failure, completion);
            }
        };
        ApiClient.Callback<List<Models.Friend>> incomingCallback = new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.Friend> value) {
                if (!isGenerationCurrent(account, generation)) return;
                incoming[0] = value;
                friendSnapshotRequestDone(account, generation, snapshotVersion,
                        accepted, incoming, remaining, failure, completion);
            }
            @Override public void onFailure(ApiClient.ApiFailure apiFailure) {
                if (!isGenerationCurrent(account, generation)) return;
                if (failure[0] == null) failure[0] = apiFailure;
                friendSnapshotRequestDone(account, generation, snapshotVersion,
                        accepted, incoming, remaining, failure, completion);
            }
        };
        api.friends(acceptedCallback);
        api.incomingFriendRequests(incomingCallback);
    }

    private void friendSnapshotRequestDone(
            String account,
            long generation,
            long snapshotVersion,
            List<Models.Friend>[] accepted,
            List<Models.Friend>[] incoming,
            int[] remaining,
            Exception[] failure,
            Completion completion) {
        if (--remaining[0] != 0 || !isGenerationCurrent(account, generation)) return;
        if (!isSnapshotVersionCurrent(friendshipSnapshotVersions, account, snapshotVersion)) {
            completion.done(null);
            return;
        }
        if (failure[0] != null) {
            completion.done(failure[0]);
            return;
        }
        databaseExecutor.execute(() -> {
            try {
                if (!isGenerationCurrent(account, generation)) return;
                if (isSnapshotVersionCurrent(friendshipSnapshotVersions, account, snapshotVersion)) {
                    localStore.replaceFriendSnapshot(account, combineFriends(accepted[0], incoming[0]), nowIso());
                }
                mainHandler.post(() -> {
                    if (isGenerationCurrent(account, generation)) completion.done(null);
                });
            } catch (Exception exception) {
                mainHandler.post(() -> {
                    if (isGenerationCurrent(account, generation)) {
                        completion.done(isSnapshotVersionCurrent(
                                friendshipSnapshotVersions, account, snapshotVersion) ? exception : null);
                    }
                });
            }
        });
    }

    private void syncConversationOnMain(
            String account, String conversation, long generation, ChatRepository.Callback<Void> callback) {
        if (!isGenerationCurrent(account, generation)) return;
        String key = key(account, conversation);
        List<ChatRepository.Callback<Void>> existing = conversationSyncWaiters.get(key);
        if (existing != null && conversationSyncGenerations.getOrDefault(key, -1L) == generation) {
            addCallback(existing, callback);
            return;
        }
        List<ChatRepository.Callback<Void>> waiters = new ArrayList<>();
        addCallback(waiters, callback);
        conversationSyncWaiters.put(key, waiters);
        conversationSyncGenerations.put(key, generation);
        databaseExecutor.execute(() -> {
            try {
                if (!isGenerationCurrent(account, generation)) return;
                ConversationSyncStateEntity state = localStore.database().conversationSyncStateDao()
                        .get(account, conversation);
                long cursor = state == null ? 0 : state.lastSyncedSequence;
                mainHandler.post(() -> {
                    if (!isGenerationCurrent(account, generation)) return;
                    if (cursor == 0) requestLatestPage(account, conversation, key, generation);
                    else fetchDeltaPage(account, conversation, key, generation, Math.max(0, cursor));
                });
            } catch (Exception exception) {
                mainHandler.post(() -> finishConversation(key, generation, exception));
            }
        });
    }

    private void requestLatestPage(String account, String conversation, String key, long generation) {
        if (!isGenerationCurrent(account, generation)) return;
        api.latestMessages(UUID.fromString(conversation), HISTORY_PAGE_SIZE, new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.WireMessage> page) {
                if (!isGenerationCurrent(account, generation)) return;
                List<Models.WireMessage> safePage = page == null ? List.of() : page;
                long firstSequence = minSequence(safePage);
                boolean historyComplete = safePage.size() < HISTORY_PAGE_SIZE;
                databaseExecutor.execute(() -> {
                    try {
                        if (!isGenerationCurrent(account, generation)) return;
                        String syncedAt = nowIso();
                        localStore.persistHistoryPage(account, conversation, safePage, historyComplete, syncedAt);
                        // Seed only a bounded history window. Forward sync starts immediately after
                        // its oldest row so lastSyncedSequence never jumps over an unscanned gap.
                        long deltaStart = Math.max(0, firstSequence - 1);
                        if (firstSequence <= 0) mainHandler.post(() -> finishConversation(key, generation, null));
                        else mainHandler.post(() -> fetchDeltaPage(account, conversation, key, generation, deltaStart));
                    } catch (Exception exception) {
                        mainHandler.post(() -> finishConversation(key, generation, exception));
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (isGenerationCurrent(account, generation)) finishConversation(key, generation, failure);
            }
        });
    }

    private void fetchDeltaPage(String account, String conversation, String key, long generation, long cursor) {
        if (!isGenerationCurrent(account, generation)) return;
        api.messagesAfter(UUID.fromString(conversation), cursor, new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.WireMessage> page) {
                if (!isGenerationCurrent(account, generation)) return;
                List<Models.WireMessage> safePage = page == null ? List.of() : page;
                long nextCursor = maxSequence(safePage);
                if (safePage.isEmpty() || nextCursor <= cursor) {
                    finishConversation(key, generation, null);
                    return;
                }
                databaseExecutor.execute(() -> {
                    try {
                        if (!isGenerationCurrent(account, generation)) return;
                        localStore.persistDeltaPage(account, conversation, safePage, nextCursor, nowIso());
                        if (safePage.size() >= DELTA_PAGE_SIZE) {
                            mainHandler.post(() -> fetchDeltaPage(account, conversation, key, generation, nextCursor));
                        } else {
                            mainHandler.post(() -> finishConversation(key, generation, null));
                        }
                    } catch (Exception exception) {
                        mainHandler.post(() -> finishConversation(key, generation, exception));
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (isGenerationCurrent(account, generation)) finishConversation(key, generation, failure);
            }
        });
    }

    private static long minSequence(List<Models.WireMessage> page) {
        long min = Long.MAX_VALUE;
        if (page != null) for (Models.WireMessage message : page) {
            if (message != null) min = Math.min(min, message.sequenceNumber);
        }
        return min == Long.MAX_VALUE ? 0 : min;
    }

    void clearAccount(String accountId, ChatRepository.Callback<Void> callback) {
        final String account;
        try {
            account = required(accountId, "accountId");
        } catch (Exception exception) {
            complete(callback, exception);
            return;
        }
        // Invalidate synchronously so a late REST callback cannot enqueue an old-generation write.
        accountGenerations.computeIfAbsent(account, ignored -> new AtomicLong()).incrementAndGet();
        conversationSnapshotVersions.remove(account);
        friendshipSnapshotVersions.remove(account);
        profileSnapshotVersions.remove(account);
        mainHandler.post(() -> {
            accountSyncWaiters.remove(account);
            accountSyncGenerations.remove(account);
            friendshipSyncWaiters.remove(account);
            friendshipSyncGenerations.remove(account);
            friendshipSyncNeedsAnotherPass.remove(account);
            lastSnapshotRefreshMillis.remove(account);
            String prefix = account + ":";
            recallSyncGenerations.keySet().removeIf(key -> key.startsWith(prefix));
            recallSyncNeedsAnotherPass.removeIf(key -> key.startsWith(prefix));
            for (String key : new ArrayList<>(conversationSyncWaiters.keySet())) {
                if (key.startsWith(prefix)) {
                    conversationSyncWaiters.remove(key);
                    conversationSyncGenerations.remove(key);
                }
            }
            for (String key : new ArrayList<>(historyWaiters.keySet())) {
                if (key.startsWith(prefix)) {
                    historyWaiters.remove(key);
                    historyGenerations.remove(key);
                }
            }
        });
        // Queue deletion immediately on the same serial executor as sync writes. This keeps it ahead
        // of Activity teardown; earlier writes finish first and later writes fail the generation check.
        databaseExecutor.execute(() -> {
            try {
                localStore.clearAccount(account);
                complete(callback, null);
            } catch (Exception exception) {
                complete(callback, exception);
            }
        });
    }

    long generationForAccount(String accountId) {
        String account = required(accountId, "accountId");
        return accountGenerations.computeIfAbsent(account, ignored -> new AtomicLong()).get();
    }

    long nextProfileSnapshotVersion(String accountId) {
        return nextSnapshotVersion(profileSnapshotVersions, required(accountId, "accountId"));
    }

    boolean isProfileSnapshotCurrent(String accountId, long version) {
        return isSnapshotVersionCurrent(profileSnapshotVersions, accountId, version);
    }

    private long nextConversationSnapshotVersion(String accountId) {
        return nextSnapshotVersion(conversationSnapshotVersions, accountId);
    }

    long nextFriendshipSnapshotVersion(String accountId) {
        return nextSnapshotVersion(friendshipSnapshotVersions, accountId);
    }

    private static long nextSnapshotVersion(
            ConcurrentHashMap<String, AtomicLong> versions, String accountId) {
        return versions.computeIfAbsent(accountId, ignored -> new AtomicLong()).incrementAndGet();
    }

    private static boolean isSnapshotVersionCurrent(
            ConcurrentHashMap<String, AtomicLong> versions, String accountId, long version) {
        AtomicLong current = versions.get(accountId);
        return current != null && current.get() == version;
    }

    boolean isGenerationCurrent(String accountId, long expectedGeneration) {
        return generationForAccount(accountId) == expectedGeneration;
    }

    private void finishAccountSync(String account, long generation, Exception failure) {
        if (accountSyncGenerations.getOrDefault(account, -1L) != generation) return;
        accountSyncGenerations.remove(account);
        List<ChatRepository.Callback<Void>> waiters = accountSyncWaiters.remove(account);
        if (waiters == null) return;
        for (ChatRepository.Callback<Void> waiter : waiters) complete(waiter, failure);
    }

    private void finishFriendships(String account, long generation, Exception failure) {
        if (friendshipSyncGenerations.getOrDefault(account, -1L) != generation) return;
        if (friendshipSyncNeedsAnotherPass.remove(account) && isGenerationCurrent(account, generation)) {
            long snapshotVersion = nextFriendshipSnapshotVersion(account);
            refreshFriendships(account, generation, snapshotVersion,
                    nextFailure -> finishFriendships(account, generation, nextFailure));
            return;
        }
        friendshipSyncGenerations.remove(account);
        List<ChatRepository.Callback<Void>> waiters = friendshipSyncWaiters.remove(account);
        if (waiters == null) return;
        for (ChatRepository.Callback<Void> waiter : waiters) complete(waiter, failure);
    }

    private void finishConversation(String key, long generation, Exception failure) {
        if (conversationSyncGenerations.getOrDefault(key, -1L) != generation) return;
        conversationSyncGenerations.remove(key);
        List<ChatRepository.Callback<Void>> waiters = conversationSyncWaiters.remove(key);
        if (waiters == null) return;
        for (ChatRepository.Callback<Void> waiter : waiters) complete(waiter, failure);
    }

    private void finishHistory(String key, long generation, ChatRepository.HistoryPage page, Exception failure) {
        if (historyGenerations.getOrDefault(key, -1L) != generation) return;
        historyGenerations.remove(key);
        List<ChatRepository.Callback<ChatRepository.HistoryPage>> waiters = historyWaiters.remove(key);
        if (waiters == null) return;
        for (ChatRepository.Callback<ChatRepository.HistoryPage> waiter : waiters) {
            completeHistory(waiter, page, failure);
        }
    }

    private boolean isSnapshotFresh(String account) {
        Long lastRefresh = lastSnapshotRefreshMillis.get(account);
        return lastRefresh != null && System.currentTimeMillis() - lastRefresh < SNAPSHOT_FRESHNESS_MILLIS;
    }

    private void complete(ChatRepository.Callback<Void> callback, Exception failure) {
        if (callback == null) return;
        mainHandler.post(() -> {
            if (failure == null) callback.onSuccess(null);
            else callback.onFailure(failure);
        });
    }

    private void completeHistory(ChatRepository.Callback<ChatRepository.HistoryPage> callback,
            ChatRepository.HistoryPage page, Exception failure) {
        if (callback == null) return;
        mainHandler.post(() -> {
            if (failure == null) callback.onSuccess(page);
            else callback.onFailure(failure);
        });
    }

    private void completeIfCurrent(
            String account, long generation, ChatRepository.Callback<Void> callback, Exception failure) {
        if (isGenerationCurrent(account, generation)) complete(callback, failure);
    }

    private static void addCallback(List<ChatRepository.Callback<Void>> callbacks,
            ChatRepository.Callback<Void> callback) {
        if (callback != null) callbacks.add(callback);
    }

    private static void addHistoryCallback(
            List<ChatRepository.Callback<ChatRepository.HistoryPage>> callbacks,
            ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
        if (callback != null) callbacks.add(callback);
    }

    private static List<Models.Friend> combineFriends(
            List<Models.Friend> accepted, List<Models.Friend> incoming) {
        Map<UUID, Models.Friend> byId = new LinkedHashMap<>();
        if (accepted != null) for (Models.Friend friend : accepted) {
            if (friend != null && friend.userId != null) byId.put(friend.userId, friend);
        }
        if (incoming != null) for (Models.Friend friend : incoming) {
            if (friend != null && friend.userId != null) byId.put(friend.userId, friend);
        }
        return new ArrayList<>(byId.values());
    }

    private static long maxSequence(List<Models.WireMessage> page) {
        long max = 0;
        if (page != null) for (Models.WireMessage message : page) {
            if (message != null) max = Math.max(max, message.sequenceNumber);
        }
        return max;
    }

    private static String key(String account, String conversation) {
        return account + ":" + conversation;
    }

    static String nowIso() {
        return Instant.now().toString();
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }

    private static String requiredId(UUID value, String field) {
        if (value == null) throw new IllegalArgumentException(field + " is required.");
        return value.toString();
    }

    private interface Completion {
        void done(Exception failure);
    }

    private final class SnapshotAggregate {
        private int remaining;
        private Exception firstFailure;
        private boolean completed;
        private final Completion completion;

        SnapshotAggregate(int count, Completion completion) {
            this.remaining = count;
            this.completion = completion;
        }

        synchronized void done(Exception failure) {
            if (completed) return;
            if (failure != null && firstFailure == null) firstFailure = failure;
            if (--remaining == 0) {
                completed = true;
                mainHandler.post(() -> completion.done(firstFailure));
            }
        }
    }
}
