package com.chatapp.android.data;

import android.os.Handler;
import android.os.Looper;

import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;

/** Sends and opens reaction packets under the same conversation keys as messages. */
public final class MessageReactionClient {
    public record Reaction(UUID messageId, UUID userId, UUID operationId, long revision, int code, boolean additive) {}

    private final ApiClient api;
    private final ConversationKeyManager keys;
    private final Executor cryptoIo;
    private final Handler main = new Handler(Looper.getMainLooper());

    public MessageReactionClient(ApiClient api, ConversationKeyManager keys, Executor cryptoIo) {
        this.api = api;
        this.keys = keys;
        this.cryptoIo = cryptoIo;
    }

    public void load(UUID conversationId, List<UUID> messageIds, Session session,
            DeviceIdentityManager.DeviceIdentity identity, ApiClient.Callback<List<Reaction>> callback) {
        loadPage(conversationId, messageIds, 0, session.userId().toString(), identity, new ArrayList<>(), callback);
    }

    private void loadPage(UUID conversationId, List<UUID> messageIds, long after, String accountId,
            DeviceIdentityManager.DeviceIdentity identity, List<Models.MessageReaction> packets,
            ApiClient.Callback<List<Reaction>> callback) {
        api.messageReactionEvents(conversationId, messageIds, after, accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.MessageReactionPage page) {
                packets.addAll(page.reactions());
                if (page.nextAfter() == 0) {
                    decode(conversationId, packets, identity, callback);
                } else if (page.nextAfter() > after) {
                    loadPage(conversationId, messageIds, page.nextAfter(), accountId, identity, packets, callback);
                } else {
                    callback.onFailure(invalidReaction());
                }
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (after != 0 || failure.httpStatus() != 404) {
                    callback.onFailure(failure);
                    return;
                }
                api.messageReactions(conversationId, messageIds, accountId, new ApiClient.Callback<>() {
                    @Override public void onSuccess(List<Models.MessageReaction> legacy) {
                        decode(conversationId, legacy, identity, callback);
                    }
                    @Override public void onFailure(ApiClient.ApiFailure unavailable) {
                        callback.onFailure(unavailable);
                    }
                });
            }
        });
    }

    public void append(Models.Conversation conversation, UUID messageId, int code, Session session,
            DeviceIdentityManager.DeviceIdentity identity, ApiClient.Callback<Reaction> callback) {
        keys.prepareReaction(conversation, session.userId(), identity, messageId, new ApiClient.Callback<>() {
            @Override public void onSuccess(ConversationKeyManager.PreparedSend prepared) {
                execute(() -> {
                    UUID keyId = prepared.key().keyId();
                    String nonce = prepared.nonces().get(0);
                    try (ConversationKeyManager.WriteKey key = prepared.key()) {
                        String ciphertext = MessageCrypto.encryptReaction(conversation.id, keyId, identity.deviceId(),
                                prepared.messageId(), messageId, code, nonce, key.bytes());
                        api.appendMessageReaction(conversation.id, messageId, prepared.messageId(), keyId, nonce,
                                ciphertext, session.userId().toString(), new ApiClient.Callback<>() {
                                    @Override public void onSuccess(Models.MessageReaction packet) {
                                        decode(conversation.id, List.of(packet), identity, new ApiClient.Callback<>() {
                                            @Override public void onSuccess(List<Reaction> reactions) {
                                                if (reactions.isEmpty()) callback.onFailure(invalidReaction());
                                                else callback.onSuccess(reactions.get(0));
                                            }
                                            @Override public void onFailure(ApiClient.ApiFailure failure) {
                                                callback.onFailure(failure);
                                            }
                                        });
                                    }
                                    @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
                                });
                    } catch (Exception failure) {
                        main.post(() -> callback.onFailure(invalidReaction()));
                    }
                }, prepared.key()::close);
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    private void decode(UUID conversationId, List<Models.MessageReaction> packets,
            DeviceIdentityManager.DeviceIdentity identity, ApiClient.Callback<List<Reaction>> callback) {
        if (packets.isEmpty()) {
            callback.onSuccess(List.of());
            return;
        }
        Map<UUID, List<Models.MessageReaction>> byKey = new HashMap<>();
        for (Models.MessageReaction packet : packets) {
            byKey.computeIfAbsent(packet.keyId(), ignored -> new ArrayList<>()).add(packet);
        }
        // All aggregate updates run on the main thread, including keys fetched over REST.
        List<Reaction> decoded = new ArrayList<>();
        int[] remaining = {byKey.size()};
        for (var group : byKey.entrySet()) {
            execute(() -> keys.keyForId(conversationId, group.getKey(), identity, new ApiClient.Callback<>() {
                @Override public void onSuccess(byte[] key) {
                    execute(() -> {
                        List<Reaction> results = new ArrayList<>(group.getValue().size());
                        try {
                            for (Models.MessageReaction packet : group.getValue()) {
                                try {
                                    int code = MessageCrypto.decryptReaction(conversationId, packet.keyId(),
                                            packet.senderDeviceId(), packet.clientMessageId(), packet.messageId(),
                                            packet.nonce(), packet.ciphertext(), key);
                                    results.add(new Reaction(packet.messageId(), packet.userId(), packet.clientMessageId(),
                                            packet.revision(), code, packet.additive()));
                                } catch (Exception invalidPacket) {
                                    // One corrupted packet must not hide the other reactions.
                                }
                            }
                        } finally {
                            Arrays.fill(key, (byte) 0);
                        }
                        main.post(() -> {
                            decoded.addAll(results);
                            if (--remaining[0] == 0) callback.onSuccess(decoded);
                        });
                    }, () -> Arrays.fill(key, (byte) 0));
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    main.post(() -> {
                        if (--remaining[0] == 0) callback.onSuccess(decoded);
                    });
                }
            }), () -> { });
        }
    }

    private void execute(Runnable work, Runnable onClosed) {
        try {
            cryptoIo.execute(work);
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            onClosed.run();
        }
    }

    private static ApiClient.ApiFailure invalidReaction() {
        return new ApiClient.ApiFailure(0, "REACTION_INVALID", "Không thể lưu cảm xúc. Hãy thử lại.");
    }
}
