package com.chatapp.android.data;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.os.PersistableBundle;

/** Schedules account-scoped outbox delivery using Android's durable JobScheduler. */
final class OutboxJobScheduler {
    private static final String EXTRA_ACCOUNT_ID = "account_id";
    private static final int JOB_ID_PREFIX = 0x43000000;

    private OutboxJobScheduler() {
    }

    static void schedule(Context context, String accountId) {
        if (context == null || accountId == null || accountId.isBlank()) return;
        JobScheduler scheduler = context.getApplicationContext().getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        PersistableBundle extras = new PersistableBundle();
        extras.putString(EXTRA_ACCOUNT_ID, accountId);
        int jobId = JOB_ID_PREFIX | (accountId.hashCode() & 0x00ffffff);
        JobInfo job = new JobInfo.Builder(jobId,
                new ComponentName(context, MessageOutboxJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true)
                .setExtras(extras)
                .build();
        try {
            scheduler.schedule(job);
        } catch (RuntimeException ignored) {
            // Foreground retry on resume remains available if the OS declines background work.
        }
    }

}
