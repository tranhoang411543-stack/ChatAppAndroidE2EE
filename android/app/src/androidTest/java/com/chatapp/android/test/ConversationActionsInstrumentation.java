package com.chatapp.android.test;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;

import androidx.room.Room;

import com.chatapp.android.MainActivity;
import com.chatapp.android.data.local.ChatLocalDatabase;
import com.chatapp.android.data.local.ChatLocalStore;
import com.chatapp.android.data.local.ConversationEntity;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class ConversationActionsInstrumentation {
    private static final String TIME = "2026-01-01T00:00:00Z";

    private ConversationActionsInstrumentation() {}

    static void verify(Instrumentation instrumentation) throws Exception {
        Context app = instrumentation.getTargetContext();
        require("com.chatapp.android.offlinecheck1124".equals(app.getPackageName()), "Use the isolated test app.");
        UnifiedChatRoomMigration.verify(app);
        verifyLocalHistory(app);
        verifyMenus(instrumentation, app);
    }

    private static void verifyLocalHistory(Context app) {
        UUID owner = UUID.randomUUID(), other = UUID.randomUUID(), id = UUID.randomUUID(), key = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        Models.WireMessage original = message(owner, device, key, 1);
        Models.WireMessage next = message(other, device, key, 2);
        Models.Conversation conversation = conversation(id, "DIRECT", owner, other, original,
                Models.ConversationSettings.DEFAULT);
        String account = owner.toString(), otherAccount = other.toString(), conversationId = id.toString();
        ChatLocalDatabase database = Room.inMemoryDatabaseBuilder(app, ChatLocalDatabase.class).build();
        try {
            ChatLocalStore store = new ChatLocalStore(database);
            store.replaceConversationSnapshot(account, List.of(conversation), TIME);
            store.replaceConversationSnapshot(otherAccount, List.of(conversation), TIME);

            store.saveConversationSettings(account, conversationId, new Models.ConversationSettings(true, 1L, 1));
            require(database.messageDao().getLatest(account, conversationId, 10).isEmpty(), "Old cached chat survived.");
            require(database.messageDao().getLatest(otherAccount, conversationId, 10).size() == 1,
                    "Clearing one account changed the other account's chat.");

            store.replaceConversationSnapshot(account, List.of(conversation), TIME);
            store.persistDeltaPage(account, conversationId, List.of(original), 1, TIME);
            store.acknowledgeOutboxMessage(account, conversationId, original.clientMessageId.toString(), original);
            ConversationEntity cleared = database.conversationDao().get(account, conversationId);
            require(cleared.notificationsMuted && cleared.settings().hidesSequence(cleared.latestSequence),
                    "A delayed snapshot restored the unmuted or visible conversation.");
            require(database.messageDao().getLatest(account, conversationId, 10).isEmpty(),
                    "A delayed snapshot, delta, or send acknowledgment restored cleared history.");

            List<Models.WireMessage> visible = store.persistHistoryPage(account, conversationId,
                    List.of(original, next), true, TIME);
            require(visible.equals(List.of(next)), "History returned a cleared message.");
            ConversationEntity revived = database.conversationDao().get(account, conversationId);
            require(!revived.settings().hidesSequence(revived.latestSequence) && revived.notificationsMuted,
                    "New messages must restore the conversation while preserving its mute setting.");
            require(database.messageDao().getLatest(account, conversationId, 10).size() == 1,
                    "Reopened chat must only contain new history.");
        } finally {
            database.close();
        }
    }

    private static void verifyMenus(Instrumentation instrumentation, Context app) throws Exception {
        Intent intent = new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(intent);
        UUID owner = UUID.randomUUID(), peer = UUID.randomUUID(), device = UUID.randomUUID();
        View[] rows = new View[4];
        Method conversationRow = MainActivity.class.getDeclaredMethod("conversationRow", Models.Conversation.class);
        Method friendRow = MainActivity.class.getDeclaredMethod("friendRow", Models.Friend.class, boolean.class);
        Field session = MainActivity.class.getDeclaredField("session");
        Field row = conversationRow.getReturnType().getDeclaredField("row");
        conversationRow.setAccessible(true);
        friendRow.setAccessible(true);
        session.setAccessible(true);
        row.setAccessible(true);
        try {
            instrumentation.runOnMainSync(() -> {
                try {
                    Models.Conversation direct = conversation(UUID.randomUUID(), "DIRECT", owner, peer, null,
                            Models.ConversationSettings.DEFAULT);
                    Models.Conversation group = conversation(UUID.randomUUID(), "GROUP", owner, peer, null,
                            new Models.ConversationSettings(true, null, 1));
                    Models.Friend friend = new Models.Friend(peer, "friend", "Bạn kiểm thử", "ACCEPTED", false);
                    rows[0] = (View) row.get(conversationRow.invoke(activity, direct));
                    rows[1] = (View) row.get(conversationRow.invoke(activity, group));
                    rows[2] = (View) friendRow.invoke(activity, friend, false);
                    rows[3] = (View) friendRow.invoke(activity, friend, true);
                    LinearLayout list = new LinearLayout(activity);
                    list.setOrientation(LinearLayout.VERTICAL);
                    for (View item : rows) list.addView(item);
                    activity.setContentView(list);
                    // Render the rows before assigning the in-memory session so avatar loading
                    // does not try to authenticate against the empty session store.
                    Instant expiry = Instant.now().plusSeconds(600);
                    session.set(activity, new Session(owner, device, "fixture", expiry, "fixture", expiry));
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError(failure);
                }
            });
            instrumentation.runOnMainSync(() -> require(rows[0].performLongClick(), "Direct row has no long press."));
            findText(instrumentation, "Tắt thông báo");
            chooseText(instrumentation, "Xóa cuộc trò chuyện");
            findText(instrumentation, "Xóa cuộc trò chuyện?");
            chooseText(instrumentation, "Hủy");

            instrumentation.runOnMainSync(() -> require(rows[1].performLongClick(), "Group row has no long press."));
            findText(instrumentation, "Bật thông báo");
            findText(instrumentation, "Xóa cuộc trò chuyện");
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);

            instrumentation.runOnMainSync(() -> require(rows[2].performLongClick(), "Friend row has no long press."));
            chooseText(instrumentation, "Xóa bạn bè");
            findText(instrumentation, "Xóa Bạn kiểm thử khỏi bạn bè?");
            chooseText(instrumentation, "Hủy");
            instrumentation.runOnMainSync(() -> require(!rows[3].isLongClickable(),
                    "An incoming friend request exposed the unfriend action."));
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static AccessibilityNodeInfo findText(Instrumentation instrumentation, String label) {
        long deadline = SystemClock.uptimeMillis() + 5000;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo match = matchingText(instrumentation.getUiAutomation().getRootInActiveWindow(), label);
            if (match != null) return match;
            SystemClock.sleep(50);
        }
        throw new AssertionError("Dialog text missing: " + label);
    }

    private static AccessibilityNodeInfo matchingText(AccessibilityNodeInfo node, String label) {
        if (node == null) return null;
        if (node.getText() != null && label.equalsIgnoreCase(node.getText().toString())) return node;
        for (int index = 0; index < node.getChildCount(); index++) {
            AccessibilityNodeInfo match = matchingText(node.getChild(index), label);
            if (match != null) return match;
        }
        return null;
    }

    private static void chooseText(Instrumentation instrumentation, String label) {
        AccessibilityNodeInfo node = findText(instrumentation, label);
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        require(!bounds.isEmpty(), "Dialog action has no touch bounds: " + label);
        long time = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, bounds.centerX(), bounds.centerY(), 0);
        MotionEvent release = MotionEvent.obtain(
                time, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, bounds.centerX(), bounds.centerY(), 0);
        try {
            instrumentation.sendPointerSync(press);
            instrumentation.sendPointerSync(release);
        } finally {
            press.recycle();
            release.recycle();
        }
    }

    private static Models.Conversation conversation(UUID id, String type, UUID owner, UUID peer,
            Models.WireMessage preview, Models.ConversationSettings settings) {
        return new Models.Conversation(id, type, "Nhóm kiểm thử", owner, null, "ACTIVE", true, false,
                List.of(owner, peer), Map.of(peer, "Bạn kiểm thử"), preview == null ? 0 : preview.sequenceNumber,
                preview, null, settings);
    }

    private static Models.WireMessage message(UUID user, UUID device, UUID key, long sequence) {
        return new Models.WireMessage(UUID.randomUUID(), UUID.randomUUID(), device, user,
                sequence, key, "TEXT", "nonce", "ciphertext", TIME, List.of(), null, null);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
