package com.chatapp.android.test;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.chatapp.android.BuildConfig;
import com.chatapp.android.MainActivity;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.storage.SecureSessionStore;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises a membership event against the real chat tab and its Room snapshot. */
final class GroupLiveSyncInstrumentation {
    private static final String GROUP_TITLE = "Nhóm vừa được thêm";
    private static final int PORT = 18167;

    private GroupLiveSyncInstrumentation() {}

    static void run(Instrumentation runner, boolean duringTransition) throws Exception {
        var context = runner.getTargetContext();
        URI base = URI.create(BuildConfig.API_BASE_URL);
        require("com.chatapp.android.offlinecheck1124".equals(context.getPackageName())
                && "127.0.0.1".equals(base.getHost()) && base.getPort() == PORT,
                "Use the isolated offline regression build and loopback endpoint.");
        SecureSessionStore sessions = new SecureSessionStore(context);
        sessions.clear();
        UUID user = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(3600);
        Session session = new Session(user, UUID.randomUUID(), "group-fixture", expires, "group-fixture", expires);
        try (FixtureServer server = new FixtureServer(user)) {
            MainActivity activity = (MainActivity) runner.startActivitySync(
                    new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                sessions.save(session);
                onMain(runner, () -> {
                    field("session").set(activity, session);
                    field("networkAvailable").setBoolean(activity, true);
                    var showHome = MainActivity.class.getDeclaredMethod(
                            "showHome", Class.forName("com.chatapp.android.MainActivity$Tab"));
                    showHome.setAccessible(true);
                    Object chats = Arrays.stream(showHome.getParameterTypes()[0].getEnumConstants())
                            .filter(value -> "CHATS".equals(((Enum<?>) value).name())).findFirst().orElseThrow();
                    showHome.invoke(activity, chats);
                    var connect = MainActivity.class.getDeclaredMethod("connectRealtime");
                    connect.setAccessible(true);
                    connect.invoke(activity);
                    return null;
                });
                require(server.connected.await(8, TimeUnit.SECONDS), "The recipient's WebSocket did not connect.");
                long deadline = SystemClock.uptimeMillis() + 8000;
                while (!onMain(runner, () -> field("homeSyncAttemptFinished").getBoolean(activity))) {
                    require(SystemClock.uptimeMillis() < deadline, "The initial account snapshot did not finish.");
                    SystemClock.sleep(25);
                }
                require(!onMain(runner, () -> field("homeSyncLastFailed").getBoolean(activity)),
                        "The initial account snapshot failed.");
                require(server.initialHistoryRequested.await(5, TimeUnit.SECONDS),
                        "The initial chat refresh did not reach its history request.");
                if (duringTransition) {
                    verifyUpdateDuringTransition(runner, activity, server);
                } else {
                    server.invite(true);
                    onMain(runner, () -> {
                        openGroupFilter(activity);
                        return null;
                    });
                }
                deadline = SystemClock.uptimeMillis() + 3500;
                while (onMain(runner, () -> findText(activity.getWindow().getDecorView(), GROUP_TITLE)) == null) {
                    require(SystemClock.uptimeMillis() < deadline,
                            "New group missing from Chat nhóm with the app open; fresh group-list responses: "
                                    + server.responsesWithGroup.get());
                    SystemClock.sleep(25);
                }
            } finally {
                runner.runOnMainSync(activity::finish);
                runner.waitForIdleSync();
            }
        } finally {
            sessions.clear();
        }
    }

    private static void verifyUpdateDuringTransition(Instrumentation runner, MainActivity activity,
            FixtureServer server) throws Exception {
        Field animatorField = field("chatFilterTransitionAnimator");
        CountDownLatch paused = new CountDownLatch(1);
        AtomicReference<Animator> incoming = new AtomicReference<>();
        onMain(runner, () -> {
            openGroupFilter(activity);
            Animator outgoing = (Animator) animatorField.get(activity);
            require(outgoing != null, "The Chat nhóm transition did not start.");
            outgoing.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    try {
                        Animator replacement = (Animator) animatorField.get(activity);
                        if (replacement == null || replacement == animation) return;
                        replacement.pause();
                        incoming.set(replacement);
                        paused.countDown();
                    } catch (IllegalAccessException failure) {
                        throw new AssertionError(failure);
                    }
                }
            });
            return null;
        });
        require(paused.await(4, TimeUnit.SECONDS), "Could not pause the incoming group filter transition.");
        try {
            server.invite(false);
            onMain(runner, () -> {
                var refresh = MainActivity.class.getDeclaredMethod("refreshConversationCache");
                refresh.setAccessible(true);
                refresh.invoke(activity);
                return null;
            });
            Field cached = field("cachedHomeConversations");
            long deadline = SystemClock.uptimeMillis() + 3500;
            while (!onMain(runner, () -> ((List<?>) cached.get(activity)).stream().anyMatch(
                    row -> row instanceof Models.Conversation item && GROUP_TITLE.equals(item.title)))) {
                require(SystemClock.uptimeMillis() < deadline, "The updated Room snapshot did not reach the group panel.");
                SystemClock.sleep(25);
            }
        } finally {
            runner.runOnMainSync(incoming.get()::resume);
        }
    }

    private static void openGroupFilter(MainActivity activity) {
        View filter = findText(activity.getWindow().getDecorView(), "Chat nhóm");
        require(filter != null, "The Chat nhóm filter was missing.");
        filter.performClick();
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field member = MainActivity.class.getDeclaredField(name);
        member.setAccessible(true);
        return member;
    }

    private static View findText(View view, String text) {
        if (!view.isShown()) return null;
        if (view instanceof TextView label && text.contentEquals(label.getText())) return label;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                View found = findText(group.getChildAt(index), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static <T> T onMain(Instrumentation runner, java.util.concurrent.Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        runner.runOnMainSync(task);
        return task.get();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class FixtureServer implements AutoCloseable {
        private final ServerSocket listener;
        private final UUID group = UUID.randomUUID();
        private final UUID existingGroup = UUID.randomUUID();
        private final String profileJson;
        private final String initialGroupsJson;
        private final String updatedGroupsJson;
        private final CountDownLatch connected = new CountDownLatch(1);
        private final CountDownLatch initialHistoryRequested = new CountDownLatch(1);
        private final AtomicInteger responsesWithGroup = new AtomicInteger();
        private volatile Socket websocket;
        private volatile boolean invited;

        FixtureServer(UUID user) throws Exception {
            UUID owner = UUID.randomUUID();
            profileJson = new JSONObject().put("id", user).put("handle", "fixture").put("displayName", "Bạn thử").toString();
            JSONArray groups = new JSONArray().put(groupJson(existingGroup, "Nhóm đang tham gia", owner, user));
            initialGroupsJson = groups.toString();
            updatedGroupsJson = groups.put(groupJson(group, GROUP_TITLE, owner, user)).toString();
            listener = new ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"));
            Thread worker = new Thread(this::serve, "group-live-sync-fixture");
            worker.setDaemon(true);
            worker.start();
        }

        private static JSONObject groupJson(UUID id, String title, UUID owner, UUID user) throws Exception {
            return new JSONObject().put("id", id).put("type", "GROUP")
                    .put("title", title).put("ownerUserId", owner).put("status", "ACTIVE")
                    .put("keyId", UUID.randomUUID()).put("keyReady", true).put("keySetupRequired", false)
                    .put("members", new JSONArray().put(new JSONObject().put("userId", owner))
                            .put(new JSONObject().put("userId", user)));
        }

        void invite(boolean notify) throws IOException {
            invited = true;
            if (!notify) return;
            byte[] event = ("{\"type\":\"conversation.members.changed\",\"conversationId\":\"" + group + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            OutputStream output = websocket.getOutputStream();
            output.write(new byte[] {(byte) 0x81, (byte) event.length});
            output.write(event);
            output.flush();
        }

        private void serve() {
            while (!listener.isClosed()) {
                try {
                    Socket client = listener.accept();
                    try {
                        client.setSoTimeout(4000);
                        respond(client);
                    } finally {
                        if (client != websocket) client.close();
                    }
                } catch (Exception failure) {
                    if (!listener.isClosed()) android.util.Log.w("GroupLiveSyncFixture", "Loopback request failed", failure);
                }
            }
        }

        private void respond(Socket client) throws Exception {
            BufferedReader input = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            String request = input.readLine();
            if (request == null) return;
            String path = request.split(" ")[1].split("\\?", 2)[0];
            String websocketKey = null;
            for (String header; (header = input.readLine()) != null && !header.isEmpty();) {
                if (header.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
                    websocketKey = header.substring(header.indexOf(':') + 1).trim();
                }
            }
            OutputStream output = client.getOutputStream();
            if ("/ws/events".equals(path)) {
                String accept = Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest(
                        (websocketKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)),
                        Base64.NO_WRAP);
                output.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                output.flush();
                websocket = client;
                connected.countDown();
                return;
            }
            String json = "/v1/me".equals(path) ? profileJson : "[]";
            if ("/v1/conversations".equals(path)) {
                if (invited) {
                    json = updatedGroupsJson;
                    responsesWithGroup.incrementAndGet();
                } else {
                    json = initialGroupsJson;
                }
            }
            if (path.equals("/v1/conversations/" + existingGroup + "/messages")) {
                initialHistoryRequested.countDown();
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            output.write(body);
            output.flush();
        }

        @Override public void close() throws IOException {
            listener.close();
            if (websocket != null) websocket.close();
        }
    }
}
