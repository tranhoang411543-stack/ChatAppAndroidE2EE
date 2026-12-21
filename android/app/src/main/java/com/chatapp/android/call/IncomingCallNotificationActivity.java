package com.chatapp.android.call;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;
import android.widget.Toast;

import com.chatapp.android.R;
import com.chatapp.android.crypto.AccountIdentityManager;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.ConversationKeyStore;
import com.chatapp.android.storage.SecureSessionStore;

import java.security.GeneralSecurityException;
import java.util.UUID;

/** Shows only the incoming call and uses the same authenticated call flow as the chat screen. */
public final class IncomingCallNotificationActivity extends Activity {
    private UUID callId;
    private ApiClient api;
    private DeviceIdentityManager.DeviceIdentity identity;
    private DirectCallController calls;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        callId = IncomingCallNotification.callId(intent);
        boolean answer = IncomingCallNotification.ANSWER.equals(intent.getAction());
        if (callId == null || (!answer && !IncomingCallNotification.OPEN.equals(intent.getAction()))
                || intent.getLongExtra(IncomingCallNotification.EXPIRES_AT, 0) <= System.currentTimeMillis()
                || IncomingCallNotification.wasDismissed(callId)) {
            showToast("Cuộc gọi này đã kết thúc.");
            finish();
            return;
        }

        SecureSessionStore sessions = new SecureSessionStore(this);
        Session session = sessions.readOrNull();
        if (session == null) {
            showToast("Hãy đăng nhập để nhận cuộc gọi.");
            finish();
            return;
        }
        DeviceIdentityManager identities = new DeviceIdentityManager(this);
        try {
            identity = identities.getOrCreate();
        } catch (GeneralSecurityException unavailableIdentity) {
            showToast("Không thể xác minh thiết bị.");
            finish();
            return;
        }
        if (!session.deviceId().equals(identity.deviceId())) {
            showToast("Không thể xác minh thiết bị.");
            finish();
            return;
        }

        setShowWhenLocked(true);
        setTurnScreenOn(true);
        TextView loading = new TextView(this);
        loading.setGravity(Gravity.CENTER);
        loading.setBackgroundColor(getColor(R.color.canvas));
        loading.setText("Đang mở cuộc gọi…");
        setContentView(loading);

        api = new ApiClient(this, sessions);
        ConversationKeyManager keys = new ConversationKeyManager(this, api, identities,
                new AccountIdentityManager(this), new DeviceTrustStore(this), new ConversationKeyStore(this));
        calls = new DirectCallController(this, api, keys, this::showToast, (failure, message) -> showToast(message),
                (account, conversation) -> { }, (peer, name) -> null);
        calls.openNotificationCall(callId, answer && savedInstanceState == null, this::finish);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (calls != null && IncomingCallNotification.ANSWER.equals(intent.getAction())
                && callId.equals(IncomingCallNotification.callId(intent))) {
            calls.answerFromNotification(callId);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (calls == null) return;
        Session session = api.currentSessionOrNull();
        if (session == null || !session.deviceId().equals(identity.deviceId())) {
            showToast("Hãy đăng nhập để nhận cuộc gọi.");
            finish();
            return;
        }
        IncomingCallNotification.setForeground(this, true);
        calls.foreground(session, identity, false);
    }

    @Override protected void onStop() {
        if (calls != null) {
            calls.background();
            IncomingCallNotification.setForeground(this, false);
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (calls != null) calls.stop();
        if (api != null) api.closeAfterPendingRequests();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == DirectCallController.PERMISSION_REQUEST && calls != null) calls.permissionsResult();
    }

    private void showToast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
