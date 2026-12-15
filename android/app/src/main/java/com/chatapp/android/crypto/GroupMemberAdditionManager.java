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

/** Wraps the group's content key for the added devices before committing membership. */
public final class GroupMemberAdditionManager {
    public interface Callback {
        void onSuccess();
        void onFailure(ApiClient.ApiFailure failure);
    }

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
        String accountId = session.userId().toString();
        List<UUID> selected = List.copyOf(members);
        api.prepareGroupAddition(group.id, operationId, selected, accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(ApiClient.GroupAddition plan) {
                if (!isCurrent(session, callback)) return;
                if (!operationId.equals(plan.operationId()) || (group.keyId != null && !group.keyId.equals(plan.keyId()))) {
                    callback.onFailure(failure("GROUP_ADDITION_CHANGED", "Yêu cầu thêm thành viên đã thay đổi."));
                    return;
                }
                if (plan.completed()) {
                    callback.onSuccess();
                    return;
                }
                conversationKeys.keyForId(group.id, plan.keyId(), sender, new ApiClient.Callback<>() {
                    @Override public void onSuccess(byte[] key) {
                        crypto.execute(() -> wrapForNewDevices(group.id, session, sender, selected, plan, key, callback));
                    }

                    @Override public void onFailure(ApiClient.ApiFailure error) {
                        callback.onFailure(error);
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure error) {
                callback.onFailure(error);
            }
        });
    }

    private void wrapForNewDevices(UUID conversationId, Session session,
            DeviceIdentityManager.DeviceIdentity sender, List<UUID> members,
            ApiClient.GroupAddition plan, byte[] key, Callback callback) {
        try {
            Set<UUID> selected = new HashSet<>(members);
            Set<UUID> represented = new HashSet<>();
            Set<UUID> seenDevices = new HashSet<>();
            List<MessageCrypto.RecipientDevice> recipients = new ArrayList<>(plan.devices().size());
            for (Models.RemoteDevice device : plan.devices()) {
                if (!selected.contains(device.userId) || !seenDevices.add(device.deviceId)) {
                    throw new IllegalStateException("Unexpected recipient device.");
                }
                represented.add(device.userId);
                recipients.add(device.toRecipientDevice());
            }
            if (!represented.equals(selected)) throw new IllegalStateException("Missing recipient device.");
            trust.verifyAndPin(sender, plan.devices());
            List<MessageCrypto.KeyEnvelope> envelopes = MessageCrypto.wrapGroupKey(
                    key, identities, sender, conversationId, plan.keyId(), recipients);
            main.post(() -> {
                if (!isCurrent(session, callback)) return;
                api.commitGroupAddition(conversationId, plan.operationId(), plan.keyId(), envelopes,
                        session.userId().toString(), new ApiClient.Callback<>() {
                            @Override public void onSuccess(Void ignored) { callback.onSuccess(); }
                            @Override public void onFailure(ApiClient.ApiFailure error) { callback.onFailure(error); }
                        });
            });
        } catch (SecurityException error) {
            main.post(() -> callback.onFailure(failure("CHAT_FINGERPRINT_CHANGED", "Khóa bảo mật thiết bị đã thay đổi.")));
        } catch (Exception error) {
            main.post(() -> callback.onFailure(failure("GROUP_RECIPIENT_KEYS_INVALID", "Không thể cấp khóa cho thiết bị thành viên.")));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private boolean isCurrent(Session session, Callback callback) {
        Session current = api.currentSessionOrNull();
        if (current != null && session.userId().equals(current.userId())
                && session.deviceId().equals(current.deviceId())) return true;
        callback.onFailure(failure("ACCOUNT_SESSION_CHANGED", "Phiên đăng nhập đã thay đổi."));
        return false;
    }

    private static ApiClient.ApiFailure failure(String code, String message) {
        return new ApiClient.ApiFailure(0, code, message);
    }
}
