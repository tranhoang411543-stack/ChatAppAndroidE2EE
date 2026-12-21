package com.chatapp.android.realtime;

import android.os.Handler;
import android.os.Looper;
import com.chatapp.android.BuildConfig;
import com.chatapp.android.model.Session;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.json.JSONObject;

/** WebSocket event transport. Events carry IDs only; message ciphertext stays on the REST API. */
public final class RealtimeSocket implements AutoCloseable {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient client = new OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build();
    private WebSocket socket;

    public interface Listener {
        void onConnected();

        void onEvent(Event event);

        void onDisconnected(String reason);
    }

    public void connect(Session session, Listener listener) {
        closeSocket();
        Request request = new Request.Builder()
                .url(toWebSocketUrl(BuildConfig.API_BASE_URL + "ws/events"))
                .header("Authorization", "Bearer " + session.accessToken())
                .build();
        socket = client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                main.post(listener::onConnected);
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                try {
                    JSONObject event = new JSONObject(text);
                    main.post(() -> listener.onEvent(new Event(
                            event.optString("type", "unknown"),
                            event.optString("conversationId", null),
                            event.optString("messageId", null),
                            event.optString("attachmentId", null),
                            event.optString("callId", null),
                            event.optString("userId", null),
                            Boolean.parseBoolean(event.optString("hasAvatar", "false")))));
                } catch (Exception ignored) {
                    // Ignore a malformed event; the client also refreshes conversation state on resume.
                }
            }

            @Override
            public void onClosing(WebSocket webSocket, int code, String reason) {
                webSocket.close(code, null);
                main.post(() -> listener.onDisconnected("Kênh realtime đã đóng."));
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable failure, Response response) {
                String detail = failure.getMessage() == null ? "Không thể kết nối realtime." : failure.getMessage();
                main.post(() -> listener.onDisconnected(detail));
            }
        });
    }

    private static String toWebSocketUrl(String httpUrl) {
        if (httpUrl.startsWith("https://")) {
            return "wss://" + httpUrl.substring("https://".length());
        }
        if (httpUrl.startsWith("http://")) {
            return "ws://" + httpUrl.substring("http://".length());
        }
        throw new IllegalArgumentException("The API URL must use http or https.");
    }

    private void closeSocket() {
        if (socket != null) {
            socket.close(1000, "client reconnect");
            socket = null;
        }
    }

    @Override
    public void close() {
        closeSocket();
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }

    public static final class Event {
        public final String type;
        public final String conversationId;
        public final String messageId;
        public final String attachmentId;
        public final String callId;
        public final String userId;
        public final boolean hasAvatar;

        private Event(String type, String conversationId, String messageId, String attachmentId,
                String callId, String userId, boolean hasAvatar) {
            this.type = type;
            this.conversationId = conversationId;
            this.messageId = messageId;
            this.attachmentId = attachmentId;
            this.callId = callId;
            this.userId = userId;
            this.hasAvatar = hasAvatar;
        }
    }
}
