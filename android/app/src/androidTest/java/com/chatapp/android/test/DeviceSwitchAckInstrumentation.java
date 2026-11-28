package com.chatapp.android.test;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;

import com.chatapp.android.BuildConfig;
import com.chatapp.android.MainActivity;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.model.Session;
import com.chatapp.android.storage.ConversationKeyStore;
import com.chatapp.android.storage.SecureSessionStore;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Regression for stale acknowledgement state after changing the device identity. */
public final class DeviceSwitchAckInstrumentation {
    private DeviceSwitchAckInstrumentation() { }

    @SuppressWarnings("unchecked")
    public static void run(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        URI base = URI.create(BuildConfig.API_BASE_URL);
        require("com.chatapp.android.offlinecheck1124".equals(context.getPackageName())
                && "127.0.0.1".equals(base.getHost()) && base.getPort() == 18167,
                "This suite requires the isolated test package and loopback endpoint.");
        DeviceIdentityManager identities = new DeviceIdentityManager(context);
        DeviceIdentityManager.DeviceIdentity source = null, target = null;
        ApiClient api = new ApiClient(context, new SecureSessionStore(context));
        ConversationKeyStore store = new ConversationKeyStore(context);
        UUID conversation = UUID.randomUUID(), epoch = UUID.randomUUID();
        byte[] oldRoot = new byte[32], transferredRoot = new byte[32];
        Arrays.fill(oldRoot, (byte) 0x14);
        Arrays.fill(transferredRoot, (byte) 0x53);
        try {
            source = identities.createFreshForAccount("switch-ack-source-" + UUID.randomUUID());
            target = identities.createFreshForAccount("switch-ack-target-" + UUID.randomUUID());
            MessageCrypto.KeyEnvelope envelope = MessageCrypto.createConversationKeyEnvelopes(transferredRoot, source,
                    conversation, epoch, 1, List.of(new MessageCrypto.RecipientDevice(
                            target.deviceId(), target.agreementPublicKey()))).get(0);
            store.save(conversation, 1, oldRoot);
            ConversationKeyManager manager = new ConversationKeyManager(api, identities, new DeviceTrustStore(context), store);
            Field field = ConversationKeyManager.class.getDeclaredField("acknowledged");
            field.setAccessible(true);
            ((Set<String>) field.get(manager)).add(conversation + ":1");
            api.setDeviceSwitchToken("isolated-switch-test");

            try (AckServer server = new AckServer(conversation, epoch, source.deviceId(), envelope, false)) {
                CountDownLatch completed = new CountDownLatch(1);
                AtomicReference<byte[]> actual = new AtomicReference<>();
                AtomicReference<ApiClient.ApiFailure> failure = new AtomicReference<>();
                manager.ensureVersion(conversation, 1, target, new ConversationKeyManager.Callback() {
                    @Override public void onSuccess(byte[] key) { actual.set(key); completed.countDown(); }
                    @Override public void onFailure(ApiClient.ApiFailure error) { failure.set(error); completed.countDown(); }
                });
                require(completed.await(8, TimeUnit.SECONDS), "Restoring the key timed out.");
                require(failure.get() == null, "Restoring the transferred key failed.");
                require(actual.get() != null && MessageDigest.isEqual(transferredRoot, actual.get()),
                        "Device switch reused an old local key instead of the target envelope.");
                Arrays.fill(actual.get(), (byte) 0);
                require(server.complete.await(5, TimeUnit.SECONDS) && server.error.get() == null,
                        "Device switch did not send a fresh server acknowledgement.");
                require(server.envelopes.get() == 1 && server.acks.get() == 1,
                        "Expected one target envelope and one acknowledgement.");
                require(store.isAcknowledged(conversation, 1), "The confirmed acknowledgement was not persisted.");
            }

            // A stale marker and in-memory acknowledgement must not hide a server failure.
            store.save(conversation, 1, oldRoot);
            try (AckServer server = new AckServer(conversation, epoch, source.deviceId(), envelope, true)) {
                CountDownLatch completed = new CountDownLatch(1);
                AtomicReference<ApiClient.ApiFailure> failure = new AtomicReference<>();
                AtomicReference<byte[]> unexpected = new AtomicReference<>();
                manager.ensureVersion(conversation, 1, target, new ConversationKeyManager.Callback() {
                    @Override public void onSuccess(byte[] key) { unexpected.set(key); completed.countDown(); }
                    @Override public void onFailure(ApiClient.ApiFailure error) { failure.set(error); completed.countDown(); }
                });
                require(completed.await(8, TimeUnit.SECONDS) && failure.get() != null && unexpected.get() == null,
                        "A failed acknowledgement was treated as successful.");
                require(server.complete.await(5, TimeUnit.SECONDS) && server.acks.get() == 1,
                        "The failed server acknowledgement was not attempted.");
                require(!store.isAcknowledged(conversation, 1), "The stale acknowledgement marker survived failure.");
            }

            MessageCrypto.KeyEnvelope wrongRecipient = new MessageCrypto.KeyEnvelope(UUID.randomUUID(),
                    envelope.ephemeralPublicKey(), envelope.hkdfSalt(), envelope.nonce(), envelope.encryptedContentKey());
            try (AckServer server = new AckServer(conversation, epoch, source.deviceId(), wrongRecipient, false)) {
                CountDownLatch completed = new CountDownLatch(1);
                AtomicReference<ApiClient.ApiFailure> failure = new AtomicReference<>();
                manager.ensureVersion(conversation, 1, target, new ConversationKeyManager.Callback() {
                    @Override public void onSuccess(byte[] key) { Arrays.fill(key, (byte) 0); completed.countDown(); }
                    @Override public void onFailure(ApiClient.ApiFailure error) { failure.set(error); completed.countDown(); }
                });
                require(completed.await(8, TimeUnit.SECONDS) && failure.get() != null,
                        "An envelope for another device was accepted.");
                require(server.envelopes.get() == 1 && server.acks.get() == 0,
                        "An invalid target envelope was acknowledged.");
            }
            verifySourceWaitRecovery(instrumentation);
        } finally {
            store.clear(conversation, 1);
            api.close();
            Arrays.fill(oldRoot, (byte) 0);
            Arrays.fill(transferredRoot, (byte) 0);
            if (source != null) identities.forgetDevice(source.deviceId());
            if (target != null) identities.forgetDevice(target.deviceId());
        }
    }

    private static final class AckServer implements AutoCloseable {
        final ServerSocket server;
        final AtomicInteger envelopes = new AtomicInteger();
        final AtomicInteger acks = new AtomicInteger();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch complete = new CountDownLatch(1);

        AckServer(UUID conversation, UUID epoch, UUID source, MessageCrypto.KeyEnvelope key, boolean failAck) throws Exception {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 18167), 2);
            server.setSoTimeout(10_000);
            Thread worker = new Thread(() -> {
                try {
                    for (int index = 0; index < 2; index++) {
                        try (Socket socket = server.accept()) {
                            socket.setSoTimeout(5000);
                            BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                            String request = input.readLine();
                            String line;
                            while ((line = input.readLine()) != null && !line.isEmpty()) { }
                            byte[] body;
                            String status;
                            if (request != null && request.startsWith("GET ") && request.contains("/envelope ")) {
                                JSONObject recipient = new JSONObject().put("recipientDeviceId", key.recipientDeviceId())
                                        .put("ephemeralPublicKey", key.ephemeralPublicKey()).put("hkdfSalt", key.hkdfSalt())
                                        .put("nonce", key.nonce()).put("encryptedContentKey", key.encryptedContentKey());
                                body = new JSONObject().put("conversationId", conversation).put("membershipVersion", 1)
                                        .put("epochId", epoch).put("senderDeviceId", source)
                                        .put("envelopeScheme", 1).put("recipientEnvelope", recipient)
                                        .toString().getBytes(StandardCharsets.UTF_8);
                                status = "200 OK";
                                envelopes.incrementAndGet();
                            } else if (request != null && request.startsWith("POST ") && request.contains("/ack ")) {
                                body = failAck ? "{\"code\":\"TEST_ACK_FAILED\",\"message\":\"Test failure\"}"
                                        .getBytes(StandardCharsets.UTF_8) : new byte[0];
                                status = failAck ? "503 Service Unavailable" : "204 No Content";
                                acks.incrementAndGet();
                            } else {
                                throw new AssertionError("Unexpected test request.");
                            }
                            OutputStream output = socket.getOutputStream();
                            output.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            output.write(body);
                            output.flush();
                        }
                    }
                } catch (Throwable failure) {
                    error.set(failure);
                } finally {
                    complete.countDown();
                }
            }, "device-switch-ack-test");
            worker.setDaemon(true);
            worker.start();
        }

        @Override public void close() throws Exception { server.close(); }
    }

    private static void verifySourceWaitRecovery(Instrumentation instrumentation) throws Exception {
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(instrumentation.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                UUID user = UUID.randomUUID();
                setField(activity, "session", new Session(user, UUID.randomUUID(), "fixture", Instant.now().plusSeconds(3600),
                        "fixture", Instant.now().plusSeconds(7200)));
                Class<?> destination = Class.forName(MainActivity.class.getName() + "$ProfileDestination");
                Object progress = enumValue(destination, "DEVICE_SYNC_PROGRESS");
                Object account = enumValue(destination, "ACCOUNT_SECURITY");
                setField(activity, "profileDestination", progress);
                setField(activity, "sourceQrReturnDestination", account);
                ApiClient.DeviceSwitchQrChallenge challenge = new ApiClient.DeviceSwitchQrChallenge(UUID.randomUUID(), "EMAIL");
                setField(activity, "sourceQrChallenge", challenge);
                setField(activity, "sourceQrTransferCompleted", true);
                setField(activity, "sourceQrFinalizationStartedAt", 1000L);
                Method check = MainActivity.class.getDeclaredMethod("handleSourceQrFinalizationWait", long.class);
                check.setAccessible(true);
                require(Boolean.TRUE.equals(check.invoke(activity, 301_000L)), "Source did not leave the stalled spinner.");
                require(Boolean.TRUE.equals(field(activity, "sourceQrWaitingInBackground")), "Source stopped monitoring the transfer.");
                require(field(activity, "sourceQrChallenge") == challenge, "The pending transfer was cancelled.");
                require(field(activity, "profileDestination") == account, "Source did not return to account security.");
                require(Boolean.FALSE.equals(check.invoke(activity, 302_000L)), "Background monitoring repeated the screen transition.");
                setField(activity, "sourceQrChallenge", null);
                Method clear = MainActivity.class.getDeclaredMethod("clearSourceDeviceSwitchQr");
                clear.setAccessible(true);
                clear.invoke(activity);
                Handler handler = (Handler) field(activity, "mainHandler");
                handler.removeCallbacks((Runnable) field(activity, "sourceQrPoll"));
                setField(activity, "session", null);
                setField(activity, "deviceSwitchToken", "fixture-transfer-token");
                setField(activity, "activityResumed", true);
                Method retry = MainActivity.class.getDeclaredMethod("showDeviceSwitchRetry");
                retry.setAccessible(true);
                retry.invoke(activity);
                Runnable poll = (Runnable) field(activity, "deviceSwitchPoll");
                require(handler.hasCallbacks(poll), "Retry screen stopped monitoring cancellation and expiry.");
                handler.removeCallbacks(poll);
                setField(activity, "deviceSwitchToken", null);
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                activity.finish();
            }
        });
        if (failure.get() != null) throw new Exception(failure.get());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object enumValue(Class<?> type, String name) {
        return Enum.valueOf((Class) type, name);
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

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
