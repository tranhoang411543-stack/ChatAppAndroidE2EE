package com.chatapp.android.crypto;

import android.os.Handler;
import android.os.Looper;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

/** Prepares all encrypted history keys before atomically adding new group members. */
public final class GroupMemberAdditionManager {
    public interface Callback {
        void onSuccess();
        void onFailure(ApiClient.ApiFailure failure);
    }

    private static final String[] KINDS = {"EPOCH", "MESSAGE", "ATTACHMENT"};
    private final ApiClient api;
    private final ConversationKeyManager conversationKeys;
    private final DeviceIdentityManager identities;
    private final DeviceTrustStore trust;
    private final ExecutorService crypto;
    private final Handler main = new Handler(Looper.getMainLooper());

    public GroupMemberAdditionManager(ApiClient api, ConversationKeyManager conversationKeys,
            DeviceIdentityManager identities, DeviceTrustStore trust, ExecutorService crypto) {
        this.api = api;
        this.conversationKeys = conversationKeys;
        this.identities = identities;
        this.trust = trust;
        this.crypto = crypto;
    }

    public void add(Models.Conversation group, Session session, DeviceIdentityManager.DeviceIdentity sender,
            List<UUID> members, UUID operationId, Callback callback) {
        if (group == null || session == null || sender == null || members == null || members.isEmpty()
                || operationId == null || !"GROUP".equals(group.type) || !session.deviceId().equals(sender.deviceId())) {
            callback.onFailure(failure("GROUP_ADDITION_INVALID", "Không thể chuẩn bị thêm thành viên."));
            return;
        }
        Run run = new Run(group, session, sender, List.copyOf(members), operationId, callback);
        run.prepare();
    }

    private final class Run {
        final Models.Conversation group;
        final Session session;
        final DeviceIdentityManager.DeviceIdentity sender;
        final List<UUID> members;
        final UUID operationId;
        final Callback callback;
        final String accountId;
        List<MessageCrypto.RecipientDevice> recipients;
        boolean finished;
        int historyRetries;

        Run(Models.Conversation group, Session session, DeviceIdentityManager.DeviceIdentity sender,
                List<UUID> members, UUID operationId, Callback callback) {
            this.group = group;
            this.session = session;
            this.sender = sender;
            this.members = members;
            this.operationId = operationId;
            this.callback = callback;
            this.accountId = session.userId().toString();
        }

        boolean current() {
            Session current = api.currentSessionOrNull();
            if (current != null && session.userId().equals(current.userId()) && session.deviceId().equals(current.deviceId())) return true;
            fail(failure("ACCOUNT_SESSION_CHANGED", "Phiên đăng nhập đã thay đổi."));
            return false;
        }

        void prepare() {
            api.prepareGroupAddition(group.id, operationId, members, accountId, new ApiClient.Callback<>() {
                @Override public void onSuccess(ApiClient.GroupAddition plan) {
                    if (!current() || finished) return;
                    if (plan.completed()) { success(); return; }
                    if (plan.membershipVersion() != group.membershipVersion) {
                        fail(failure("MEMBERSHIP_VERSION_STALE", "Nhóm đã thay đổi. Hãy chọn lại thành viên."));
                        return;
                    }
                    try {
                        if (!plan.operationId().equals(operationId)) {
                            throw new IllegalStateException("Group addition operation changed.");
                        }
                        trust.verifyAndPin(sender, plan.devices());
                        Set<UUID> selected = new HashSet<>(members);
                        Set<UUID> represented = new HashSet<>();
                        Set<UUID> seenDevices = new HashSet<>();
                        List<MessageCrypto.RecipientDevice> values = new ArrayList<>();
                        for (Models.RemoteDevice device : plan.devices()) {
                            if (!selected.contains(device.userId) || !seenDevices.add(device.deviceId)) {
                                throw new IllegalStateException("Unexpected recipient device.");
                            }
                            represented.add(device.userId);
                            values.add(device.toRecipientDevice());
                        }
                        if (!represented.equals(selected)) throw new IllegalStateException("Missing recipient device.");
                        recipients = List.copyOf(values);
                        history(0, null);
                    } catch (Exception error) {
                        fail(failure("GROUP_RECIPIENT_KEYS_INVALID", "Không thể xác minh khóa thiết bị thành viên."));
                    }
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) { fail(failure); }
            });
        }

        void history(int kindIndex, UUID after) {
            if (finished || !current()) return;
            if (kindIndex == KINDS.length) { commit(); return; }
            String kind = KINDS[kindIndex];
            api.groupAdditionHistory(group.id, operationId, kind, after, accountId, sender.deviceId(), new ApiClient.Callback<>() {
                @Override public void onSuccess(List<ApiClient.GroupHistoryKey> page) {
                    if (finished || !current()) return;
                    if (page.isEmpty()) { history(kindIndex + 1, null); return; }
                    List<ApiClient.GroupStagedEnvelope> staged = new ArrayList<>();
                    preparePage(kindIndex, page, 0, staged, () -> stagePage(staged, 0, () -> {
                        if (page.size() < 20) history(kindIndex + 1, null);
                        else history(kindIndex, page.get(page.size() - 1).id());
                    }));
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) { fail(failure); }
            });
        }

        void preparePage(int kindIndex, List<ApiClient.GroupHistoryKey> page, int index,
                List<ApiClient.GroupStagedEnvelope> staged, Runnable complete) {
            if (finished || !current()) return;
            if (index == page.size()) { complete.run(); return; }
            ApiClient.GroupHistoryKey item = page.get(index);
            if (!KINDS[kindIndex].equals(item.kind())) {
                fail(failure("GROUP_HISTORY_INVALID", "Không thể đọc khóa lịch sử nhóm."));
                return;
            }
            if ("EPOCH".equals(item.kind())) {
                conversationKeys.keyForVersion(group.id, item.membershipVersion(), sender, new ConversationKeyManager.Callback() {
                    @Override public void onSuccess(byte[] rootKey) {
                        crypto.execute(() -> {
                            try {
                                List<MessageCrypto.KeyEnvelope> values = MessageCrypto.wrapGroupKeyForNewMembers(
                                        rootKey, identities, sender, group.id, item.id(), item.membershipVersion(), recipients);
                                main.post(() -> {
                                    if (finished || !current()) return;
                                    for (MessageCrypto.KeyEnvelope value : values) staged.add(new ApiClient.GroupStagedEnvelope(item.kind(), item.id(), value));
                                    preparePage(kindIndex, page, index + 1, staged, complete);
                                });
                            } catch (Exception error) {
                                main.post(() -> fail(failure("GROUP_KEY_WRAP_FAILED", "Không thể bọc khóa nhóm.")));
                            } finally {
                                if (rootKey != null) Arrays.fill(rootKey, (byte) 0);
                            }
                        });
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) { fail(failure); }
                });
                return;
            }
            crypto.execute(() -> {
                try {
                    List<ApiClient.GroupStagedEnvelope> values = new ArrayList<>();
                    for (MessageCrypto.RecipientDevice recipient : recipients) {
                        MessageCrypto.KeyEnvelope wrapped = "MESSAGE".equals(item.kind())
                                ? MessageCrypto.rewrapLegacyMessageKey(identities, sender, group.id, item.clientMessageId(),
                                        item.senderDeviceId(), item.membershipVersion(), item.packetKind(), item.sourceEnvelope(), recipient)
                                : MessageCrypto.rewrapLegacyFileKey(identities, sender, group.id, item.id(),
                                        item.senderDeviceId(), item.membershipVersion(), item.sourceEnvelope(), recipient);
                        values.add(new ApiClient.GroupStagedEnvelope(item.kind(), item.id(), wrapped));
                    }
                    main.post(() -> {
                        if (finished || !current()) return;
                        staged.addAll(values);
                        preparePage(kindIndex, page, index + 1, staged, complete);
                    });
                } catch (Exception error) {
                    main.post(() -> fail(failure("GROUP_HISTORY_WRAP_FAILED", "Không thể bọc khóa lịch sử nhóm.")));
                }
            });
        }

        void stagePage(List<ApiClient.GroupStagedEnvelope> staged, int offset, Runnable complete) {
            if (finished || !current()) return;
            if (offset >= staged.size()) { complete.run(); return; }
            int end = Math.min(offset + 100, staged.size());
            api.stageGroupAddition(group.id, operationId, staged.subList(offset, end), accountId, new ApiClient.Callback<>() {
                @Override public void onSuccess(Void ignored) { stagePage(staged, end, complete); }
                @Override public void onFailure(ApiClient.ApiFailure failure) { fail(failure); }
            });
        }

        void commit() {
            api.commitGroupAddition(group.id, operationId, accountId, new ApiClient.Callback<>() {
                @Override public void onSuccess(Void ignored) { if (current()) success(); }
                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if ("GROUP_HISTORY_KEYS_INCOMPLETE".equals(failure.code()) && historyRetries++ < 2) {
                        history(0, null);
                    } else fail(failure);
                }
            });
        }

        void success() { if (!finished) { finished = true; callback.onSuccess(); } }
        void fail(ApiClient.ApiFailure failure) { if (!finished) { finished = true; callback.onFailure(failure); } }
    }

    private static ApiClient.ApiFailure failure(String code, String message) {
        return new ApiClient.ApiFailure(0, code, message);
    }
}
