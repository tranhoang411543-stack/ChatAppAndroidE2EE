package com.chatapp.android.call;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.chatapp.android.crypto.AccountIdentityManager;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.notifications.PushTokenRegistrar;
import com.chatapp.android.storage.ConversationKeyStore;
import com.chatapp.android.storage.SecureSessionStore;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

public final class IncomingCallWorker extends Worker {
    private static final String CALL_ID = "callId";
    private static final String EXPIRES_AT = "expiresAtEpochMillis";
    private static final String DECLINE = "decline";
    private static final long REQUEST_BUDGET_MS = 15_000L;

    public IncomingCallWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    public static boolean receivePush(Context context, Map<String, String> data) {
        String event = data.get("event");
        if (!"call.incoming".equals(event) && !"call.finished".equals(event)) return false;
        try {
            UUID id = UUID.fromString(data.get(CALL_ID));
            if ("call.finished".equals(event)) IncomingCallNotification.dismiss(context, id);
            else enqueue(context, id, Long.parseLong(data.get(EXPIRES_AT)), false);
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // Firebase data is advisory. The authenticated call API supplies the invitation.
        }
        return true;
    }

    static void enqueue(Context context, UUID id, long expiresAt, boolean decline) {
        if (expiresAt <= System.currentTimeMillis()) return;
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(IncomingCallWorker.class)
                .setInputData(new Data.Builder().putString(CALL_ID, id.toString())
                        .putLong(EXPIRES_AT, expiresAt).putBoolean(DECLINE, decline).build())
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                (decline ? "decline-call:" : "verify-incoming-call:") + id, ExistingWorkPolicy.KEEP, request);
    }

    @NonNull @Override public Result doWork() {
        Context app = getApplicationContext();
        long expiresAt = getInputData().getLong(EXPIRES_AT, 0);
        long deadline = Math.min(expiresAt, System.currentTimeMillis() + REQUEST_BUDGET_MS);
        boolean decline = getInputData().getBoolean(DECLINE, false);
        if (deadline <= System.currentTimeMillis()) return Result.success();

        UUID id;
        try {
            id = UUID.fromString(getInputData().getString(CALL_ID));
        } catch (IllegalArgumentException | NullPointerException invalidId) {
            return Result.failure();
        }
        if (!decline && (IncomingCallNotification.wasDismissed(id)
                || !PushTokenRegistrar.notificationsAllowed(app))) return Result.success();

        SecureSessionStore sessions = new SecureSessionStore(app);
        Session session = sessions.readOrNull();
        if (session == null) return Result.success();
        String account = session.userId().toString();
        ApiClient api = new ApiClient(app, sessions);
        try {
            if (decline) {
                IncomingCallWorker.<Void>await(deadline, callback -> api.declineRingingCall(id, account, callback));
                return Result.success();
            }
            Models.DirectCall call = await(deadline, callback -> api.incomingDirectCall(account, callback));
            if (call == null || !id.equals(call.id()) || !call.isRingingFor(session)) return Result.success();
            verifyOffer(app, api, session, call, deadline);
            Session current = sessions.readOrNull();
            if (!isStopped() && current != null && call.isRingingFor(current)) {
                IncomingCallNotification.rememberVerified(app, call);
            }
            return Result.success();
        } catch (TimeoutException timeout) {
            return retryUntil(expiresAt);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof ApiClient.ApiFailure apiFailure) {
                int status = apiFailure.httpStatus();
                if (status == 0 || status == 429 || status >= 500) return retryUntil(expiresAt);
            }
            return Result.failure();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Result.failure();
        } catch (Exception invalidInvitation) {
            return Result.failure();
        } finally {
            api.close();
        }
    }

    private static void verifyOffer(Context app, ApiClient api, Session session, Models.DirectCall call, long deadline)
            throws Exception {
        DeviceIdentityManager identities = new DeviceIdentityManager(app);
        DeviceIdentityManager.DeviceIdentity identity = identities.getOrCreate();
        if (!session.deviceId().equals(identity.deviceId())) throw new SecurityException("Session device changed.");
        ConversationKeyManager keys = new ConversationKeyManager(app, api, identities,
                new AccountIdentityManager(app), new DeviceTrustStore(app), new ConversationKeyStore(app));
        IncomingCallWorker.<Void>await(deadline, callback -> keys.keyForId(
                call.conversationId(), call.keyId(), identity, new ApiClient.Callback<>() {
                    @Override public void onSuccess(byte[] key) {
                        try {
                            CallSignal.openOffer(call, key);
                            callback.onSuccess(null);
                        } catch (Exception invalid) {
                            callback.onFailure(new ApiClient.ApiFailure(422, "CALL_SIGNAL_INVALID", "Tín hiệu gọi không hợp lệ."));
                        } finally {
                            Arrays.fill(key, (byte) 0);
                        }
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
                }));
    }

    private Result retryUntil(long expiresAt) {
        return getRunAttemptCount() == 0 && expiresAt > System.currentTimeMillis()
                ? Result.retry() : Result.failure();
    }

    private static <T> T await(long deadline, Consumer<ApiClient.Callback<T>> start)
            throws TimeoutException, ExecutionException, InterruptedException {
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0) throw new TimeoutException("Call request expired.");
        CompletableFuture<T> result = new CompletableFuture<>();
        start.accept(new ApiClient.Callback<>() {
            @Override public void onSuccess(T value) { result.complete(value); }
            @Override public void onFailure(ApiClient.ApiFailure failure) { result.completeExceptionally(failure); }
        });
        return result.get(remaining, TimeUnit.MILLISECONDS);
    }
}
