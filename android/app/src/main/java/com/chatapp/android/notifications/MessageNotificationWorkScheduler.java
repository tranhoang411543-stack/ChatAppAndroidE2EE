package com.chatapp.android.notifications;

import android.content.Context;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import com.chatapp.android.model.Models;
import java.util.concurrent.TimeUnit;

/** Serializes message notification work within each conversation and schedules push recovery. */
final class MessageNotificationWorkScheduler {
    private MessageNotificationWorkScheduler() {}

    static void enqueueMessage(Context context, Models.PushDelivery delivery) {
        Data input = new Data.Builder()
                .putString("messageId", delivery.messageId.toString())
                .putString("conversationId", delivery.conversationId.toString())
                .putString("sequenceNumber", Long.toString(delivery.sequenceNumber))
                .putString("conversationType", delivery.conversationType)
                .putString("title", delivery.title)
                .putString("groupAvatarId", delivery.groupAvatarId)
                .putString("senderUserId", delivery.senderUserId.toString())
                .putString("senderName", delivery.senderName)
                .putString("packetKind", delivery.packetKind)
                .build();
        enqueueMessage(context, delivery.conversationId.toString(), input);
    }

    static void enqueueMessage(Context context, String conversationId, Data input) {
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(MessageNotificationWorker.class)
                .setInputData(input)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build();
        WorkManager.getInstance(context.getApplicationContext()).beginUniqueWork(
                "message-notification-conversation-" + conversationId,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request).enqueue();
    }

    static void enqueueRecovery(Context context) {
        enqueueRecovery(context, null, null);
    }

    static void enqueueRecovery(Context context, String afterConversationId, Long afterSequenceNumber) {
        OneTimeWorkRequest.Builder builder = new OneTimeWorkRequest.Builder(PushDeliveryRecoveryWorker.class)
                .setInitialDelay(5, TimeUnit.SECONDS)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS);
        if (afterConversationId != null && afterSequenceNumber != null) {
            builder.setInputData(new Data.Builder()
                    .putString("afterConversationId", afterConversationId)
                    .putLong("afterSequenceNumber", afterSequenceNumber)
                    .build());
        }
        OneTimeWorkRequest request = builder.build();
        WorkManager.getInstance(context.getApplicationContext()).enqueueUniqueWork(
                "push-delivery-recovery", ExistingWorkPolicy.APPEND_OR_REPLACE, request);
    }
}
