package com.chatapp.android.notifications;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.SecureSessionStore;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Recovers device receipts that FCM accepted but did not deliver as a callback to this app. */
public final class PushDeliveryRecoveryWorker extends Worker {
    private static final long CALLBACK_TIMEOUT_SECONDS = 35;
    private final Context appContext;

    public PushDeliveryRecoveryWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
        appContext = context.getApplicationContext();
    }

    @NonNull
    @Override
    public Result doWork() {
        Session session = new SecureSessionStore(appContext).readOrNull();
        if (session == null) return Result.success();
        ApiClient api = new ApiClient(appContext, new SecureSessionStore(appContext));
        try {
            Result pendingFailureResult = flushSessionFailures(api, session);
            if (pendingFailureResult != null) return pendingFailureResult;
            long afterSequence = getInputData().getLong("afterSequenceNumber", -1L);
            Long afterSequenceCursor = afterSequence > 0 ? Long.valueOf(afterSequence) : null;
            List<Models.PushDelivery> deliveries = await(callback ->
                    api.pendingPushDeliveries(session.userId().toString(),
                            getInputData().getString("afterConversationId"),
                            afterSequenceCursor,
                            callback));
            if (deliveries == null) return Result.success();
            for (Models.PushDelivery delivery : deliveries) {
                MessageNotificationWorkScheduler.enqueueMessage(appContext, delivery);
            }
            if (deliveries.size() == 100) {
                Models.PushDelivery last = deliveries.get(deliveries.size() - 1);
                MessageNotificationWorkScheduler.enqueueRecovery(appContext,
                        last.conversationId.toString(), last.sequenceNumber);
            }
            return Result.success();
        } catch (ApiClient.ApiFailure failure) {
            if ("NO_NETWORK".equals(failure.code()) || "NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())
                    || failure.httpStatus() >= 500 || failure.httpStatus() == 429) {
                return Result.retry();
            }
            return Result.success();
        } catch (Exception ignored) {
            return Result.retry();
        } finally {
            api.close();
        }
    }

    private interface Starter<T> { void start(ApiClient.Callback<T> callback); }

    private Result flushSessionFailures(ApiClient api, Session session) {
        String accountId = session.userId().toString();
        for (PushDeliveryFailureStore.Entry entry : PushDeliveryFailureStore.forAccount(appContext, accountId)) {
            try {
                PushDeliveryRecoveryWorker.<Void>await(
                        callback -> api.failPushDelivery(entry.messageId, "SESSION_INVALID", accountId, callback));
                PushDeliveryFailureStore.remove(appContext, entry.messageId);
            } catch (ApiClient.ApiFailure failure) {
                if ("NO_NETWORK".equals(failure.code()) || "NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())
                        || failure.httpStatus() >= 500 || failure.httpStatus() == 429) return Result.retry();
                if ("PUSH_DELIVERY_NOT_FOUND".equals(failure.code())) {
                    PushDeliveryFailureStore.remove(appContext, entry.messageId);
                } else if (!failure.requiresSignIn() && !"AUTHENTICATION_REQUIRED".equals(failure.code())) {
                    PushDeliveryFailureStore.remove(appContext, entry.messageId);
                }
            } catch (Exception ignored) {
                return Result.retry();
            }
        }
        return null;
    }

    private static <T> T await(Starter<T> starter) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<ApiClient.ApiFailure> failure = new AtomicReference<>();
        starter.start(new ApiClient.Callback<>() {
            @Override public void onSuccess(T result) { value.set(result); latch.countDown(); }
            @Override public void onFailure(ApiClient.ApiFailure result) { failure.set(result); latch.countDown(); }
        });
        if (!latch.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new java.io.IOException("Timed out waiting for push recovery.");
        }
        if (failure.get() != null) throw failure.get();
        return value.get();
    }
}
