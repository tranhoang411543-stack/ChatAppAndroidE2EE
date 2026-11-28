package com.chatapp.android.test;

import android.app.Instrumentation;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.room.Room;

import com.chatapp.android.MainActivity;
import com.chatapp.android.BuildConfig;
import com.chatapp.android.data.ChatRepository;
import com.chatapp.android.data.MessageOutboxJobService;
import com.chatapp.android.data.local.ChatLocalDatabase;
import com.chatapp.android.data.local.ChatLocalStore;
import com.chatapp.android.data.local.MessageOutboxEntity;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.SecureSessionStore;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Exercises offline controls and the outbox only in the isolated offlinecheck1124 build. */
public final class OfflineActionsInstrumentation {
    private OfflineActionsInstrumentation() { }

    public static void run(Instrumentation instrumentation) throws Exception {
        require("com.chatapp.android.offlinecheck1124".equals(
                instrumentation.getTargetContext().getPackageName()), "Use the isolated offline test application ID.");
        URI base = URI.create(BuildConfig.API_BASE_URL);
        require("127.0.0.1".equals(base.getHost()) && base.getPort() == 18167,
                "Use the isolated loopback test endpoint.");
        verifyOutbox(instrumentation.getTargetContext());
        verifyOfflineActions(instrumentation);
    }

    private static void verifyOutbox(Context context) throws Exception {
        ChatLocalDatabase database = Room.inMemoryDatabaseBuilder(context, ChatLocalDatabase.class)
                .allowMainThreadQueries().build();
        SecureSessionStore sessions = new SecureSessionStore(context);
        ApiClient api = new ApiClient(context, sessions);
        ChatRepository repository = new ChatRepository(context, api, new ChatLocalStore(database));
        String account = UUID.randomUUID().toString();
        String otherAccount = UUID.randomUUID().toString();
        MessageOutboxEntity pending = row(account, MessageOutboxEntity.PENDING);
        MessageOutboxEntity sending = row(account, MessageOutboxEntity.SENDING);
        MessageOutboxEntity other = row(otherAccount, MessageOutboxEntity.PENDING);
        int jobId = 0x43000000 | (account.hashCode() & 0x00ffffff);
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        try {
            database.messageOutboxDao().insert(pending);
            database.messageOutboxDao().insert(sending);
            database.messageOutboxDao().insert(other);
            JobInfo job = new JobInfo.Builder(jobId, new ComponentName(context, MessageOutboxJobService.class))
                    .setMinimumLatency(15 * 60_000L).build();
            require(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS, "Could not arrange a legacy job.");
            repository.disableOutboxRecovery(account);
            require(scheduler.getPendingJob(jobId) == null, "Legacy background job was not cancelled.");
            long deadline = SystemClock.uptimeMillis() + 5000;
            while (SystemClock.uptimeMillis() < deadline && !MessageOutboxEntity.FAILED.equals(
                    database.messageOutboxDao().get(account, pending.clientMessageId).state)) {
                SystemClock.sleep(20);
            }
            MessageOutboxEntity preserved = database.messageOutboxDao().get(account, pending.clientMessageId);
            require(MessageOutboxEntity.FAILED.equals(preserved.state), "Pending packet was not marked unsent.");
            require("ciphertext".equals(preserved.ciphertext), "Unsent ciphertext was changed or removed.");
            require(MessageOutboxEntity.FAILED.equals(database.messageOutboxDao()
                    .get(account, sending.clientMessageId).state), "Interrupted packet was not marked unsent.");
            require(MessageOutboxEntity.PENDING.equals(database.messageOutboxDao()
                    .get(otherAccount, other.clientMessageId).state), "A different account was changed.");
            MessageOutboxJobService legacyService = new MessageOutboxJobService();
            require(!legacyService.onStartJob(null) && !legacyService.onStopJob(null),
                    "Legacy service still starts or reschedules delivery.");

            CountDownLatch prepared = new CountDownLatch(1);
            AtomicReference<Exception> error = new AtomicReference<>();
            UUID messageId = UUID.fromString(pending.clientMessageId);
            repository.retryOutboxMessage(account, messageId, new ChatRepository.Callback<>() {
                @Override public void onSuccess(Void ignored) { prepared.countDown(); }
                @Override public void onFailure(Exception failure) { error.set(failure); prepared.countDown(); }
            });
            require(prepared.await(5, TimeUnit.SECONDS) && error.get() == null, "Manual preparation failed.");
            CountDownLatch finished = new CountDownLatch(1);
            repository.sendOutboxMessage(account, messageId, new ChatRepository.Callback<>() {
                @Override public void onSuccess(Void ignored) { finished.countDown(); }
                @Override public void onFailure(Exception failure) { error.set(failure); finished.countDown(); }
            });
            require(finished.await(5, TimeUnit.SECONDS) && error.get() instanceof ApiClient.ApiFailure,
                    "Sending without the matching account did not fail.");
            require(MessageOutboxEntity.FAILED.equals(database.messageOutboxDao()
                    .get(account, pending.clientMessageId).state), "Failed attempt remained queued.");
            require(MessageOutboxEntity.PENDING.equals(database.messageOutboxDao()
                    .get(otherAccount, other.clientMessageId).state), "An unrelated packet was sent or modified.");

            MessageOutboxEntity unrelated = row(account, MessageOutboxEntity.PENDING);
            MessageOutboxEntity selected = row(account, MessageOutboxEntity.PENDING);
            database.messageOutboxDao().insert(unrelated);
            database.messageOutboxDao().insert(selected);
            sessions.save(new Session(UUID.fromString(account), UUID.fromString(selected.senderDeviceId),
                    "synthetic", Instant.now().plusSeconds(3600), "synthetic", Instant.now().plusSeconds(7200)));
            try (LocalSendServer server = new LocalSendServer(selected)) {
                CountDownLatch sent = new CountDownLatch(1);
                error.set(null);
                repository.sendOutboxMessage(account, UUID.fromString(selected.clientMessageId), new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Void ignored) { sent.countDown(); }
                    @Override public void onFailure(Exception failure) { error.set(failure); sent.countDown(); }
                });
                require(sent.await(8, TimeUnit.SECONDS) && error.get() == null, "Online single-packet send failed: " + error.get());
                require(server.awaitRequest(), "The selected packet request was not verified.");
                require(database.messageOutboxDao().get(account, selected.clientMessageId) == null,
                        "The acknowledged packet was not removed from the outbox.");
                require(database.messageDao().getBySequence(account, selected.conversationId, 1) != null,
                        "The acknowledged packet was not saved to history.");
                require(MessageOutboxEntity.PENDING.equals(database.messageOutboxDao()
                        .get(account, unrelated.clientMessageId).state), "Sending one packet touched another pending packet.");
            }
        } finally {
            scheduler.cancel(jobId);
            sessions.clear();
            repository.close();
            api.close();
            database.close();
        }
    }

    private static MessageOutboxEntity row(String account, String state) {
        MessageOutboxEntity row = new MessageOutboxEntity();
        row.accountId = account;
        row.clientMessageId = UUID.randomUUID().toString();
        row.conversationId = UUID.randomUUID().toString();
        row.senderDeviceId = UUID.randomUUID().toString();
        row.senderUserId = account;
        row.membershipVersion = 1;
        row.protocolVersion = 2;
        row.nonce = "nonce";
        row.ciphertext = "ciphertext";
        row.createdAt = "2026-01-01T00:00:00Z";
        row.state = state;
        return row;
    }

    /** One loopback response avoids contacting the real backend or other users. */
    private static final class LocalSendServer implements AutoCloseable {
        private final ServerSocket server;
        private final CountDownLatch received = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        LocalSendServer(MessageOutboxEntity expected) throws Exception {
            URI base = URI.create(BuildConfig.API_BASE_URL);
            require("127.0.0.1".equals(base.getHost()) && base.getPort() == 18167,
                    "Online regression requires its isolated loopback endpoint.");
            server = new ServerSocket(base.getPort(), 1, InetAddress.getByName("127.0.0.1"));
            Thread worker = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line = input.readLine();
                    require(line != null && line.startsWith("POST "), "Expected one message POST.");
                    int length = 0;
                    while ((line = input.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                            length = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                        }
                    }
                    char[] payload = new char[length];
                    int offset = 0;
                    while (offset < length) {
                        int count = input.read(payload, offset, length - offset);
                        if (count < 0) break;
                        offset += count;
                    }
                    JSONObject request = new JSONObject(new String(payload, 0, offset));
                    require(expected.clientMessageId.equals(request.getString("clientMessageId")),
                            "A different queued message was sent.");
                    JSONObject response = new JSONObject()
                            .put("id", UUID.randomUUID().toString())
                            .put("clientMessageId", expected.clientMessageId)
                            .put("senderDeviceId", expected.senderDeviceId)
                            .put("senderUserId", expected.senderUserId)
                            .put("membershipVersion", 1).put("sequenceNumber", 1)
                            .put("protocolVersion", 2).put("packetKind", "TEXT")
                            .put("nonce", expected.nonce).put("ciphertext", expected.ciphertext)
                            .put("createdAt", expected.createdAt);
                    byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                    OutputStream output = socket.getOutputStream();
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                            + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    output.write(body);
                    output.flush();
                } catch (Throwable failure) {
                    error.set(failure);
                } finally {
                    received.countDown();
                }
            }, "offline-send-check");
            worker.setDaemon(true);
            worker.start();
        }

        boolean awaitRequest() throws Exception {
            if (!received.await(5, TimeUnit.SECONDS)) return false;
            if (error.get() != null) throw new Exception(error.get());
            return true;
        }

        @Override public void close() throws Exception { server.close(); }
    }

    private static void verifyOfflineActions(Instrumentation instrumentation) throws Exception {
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(instrumentation.getTargetContext(), MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
        UUID own = UUID.randomUUID();
        UUID peer = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        Models.Friend friend = new Models.Friend(peer, "offline_test", "Bạn thử", "ACCEPTED", false);
        Models.Conversation direct = new Models.Conversation(conversationId, "DIRECT", "Bạn thử", own, 1,
                "ACTIVE", true, false, List.of(own, peer), Map.of(), null);
        Models.Conversation group = new Models.Conversation(UUID.randomUUID(), "GROUP", "Nhóm thử", own, 1,
                "ACTIVE", true, false, List.of(own, peer), Map.of(), null);
        Object originalManager = field(activity, "connectivityManager");
        try {
            onMain(instrumentation, () -> {
                setField(activity, "connectivityManager", null);
                setField(activity, "networkAvailable", false);
                setField(activity, "session", new Session(own, UUID.randomUUID(), "synthetic", Instant.now().plusSeconds(3600),
                        "synthetic", Instant.now().plusSeconds(7200)));
                setField(activity, "pendingDirectConversationId", conversationId);
                setField(activity, "pendingDirectFriend", friend);
                invoke(activity, "showConversation", new Class<?>[] {Models.Conversation.class}, direct);
                View root = activity.findViewById(android.R.id.content);
                EditText input = (EditText) findDescription(root, "Nhập tin nhắn đã mã hóa");
                View send = findDescription(root, "Gửi tin nhắn");
                View attach = findDescription(root, "Đính kèm tệp, ảnh hoặc chụp ảnh");
                View image = findDescription(root, "Chọn ảnh từ thiết bị");
                require(input != null && send != null && attach != null && image != null, "Chat controls are missing.");
                require(send.isEnabled() && attach.isEnabled() && image.isEnabled(), "Offline controls cannot be tapped.");
                input.setText("Bản nháp thử");
                send.performClick();
                attach.performClick();
                image.performClick();
                require("Bản nháp thử".contentEquals(input.getText()), "Offline actions changed the draft.");
                require(conversationId.equals(((Models.Conversation) field(activity, "selectedConversation")).id),
                        "An offline action navigated away from the conversation.");
                setField(activity, "pendingDirectConversationId", null);
                setField(activity, "pendingDirectFriend", null);
                invoke(activity, "showConversation", new Class<?>[] {Models.Conversation.class}, group);
                View groupComposer = (View) field(activity, "conversationComposer");
                EditText groupInput = (EditText) findDescription(groupComposer, "Nhập tin nhắn đã mã hóa");
                View groupSend = findDescription(groupComposer, "Gửi tin nhắn");
                View groupAttach = findDescription(groupComposer, "Đính kèm tệp, ảnh hoặc chụp ảnh");
                View groupImage = findDescription(groupComposer, "Chọn ảnh từ thiết bị");
                require(groupInput != null && groupSend.isEnabled() && groupAttach.isEnabled() && groupImage.isEnabled(),
                        "Offline group controls cannot be tapped.");
                groupInput.setText("Bản nháp nhóm");
                groupSend.performClick();
                groupAttach.performClick();
                groupImage.performClick();
                require("Bản nháp nhóm".contentEquals(groupInput.getText()), "Offline group actions changed the draft.");
                invoke(activity, "setChatStatus", new Class<?>[] {String.class}, "○ Mất mạng · đang dùng tin đã lưu");
                require(((TextView) field(activity, "chatStatus")).getVisibility() == View.GONE,
                        "Offline banner is still visible.");

                Models.Profile profile = new Models.Profile(peer, "offline_test", "Bạn thử", null, false,
                        null, false, null, null, null, null, false, null, false, "NONE");
                View row = (View) invoke(activity, "profileSearchRow",
                        new Class<?>[] {Models.Profile.class, String.class}, profile, "test");
                Button add = (Button) findDescription(row, "Kết bạn với Bạn thử");
                require(add != null && add.isEnabled(), "Friend action is unavailable.");
                add.performClick();
                require(add.isEnabled() && "Kết bạn".contentEquals(add.getText()), "Offline friend request changed the button.");
                require(((Set<?>) field(activity, "globalSearchPendingFriendRequests")).isEmpty(),
                        "Offline friend request was enqueued.");
            });
        } finally {
            onMain(instrumentation, () -> {
                setField(activity, "connectivityManager", originalManager);
                activity.finish();
            });
        }
    }

    private static View findDescription(View view, String description) {
        if (description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = findDescription(group.getChildAt(i), description);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(target, args);
    }

    private interface CheckedAction { void run() throws Exception; }

    private static void onMain(Instrumentation instrumentation, CheckedAction action) throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { action.run(); } catch (Throwable failure) { error.set(failure); }
        });
        if (error.get() != null) throw new Exception(error.get());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
