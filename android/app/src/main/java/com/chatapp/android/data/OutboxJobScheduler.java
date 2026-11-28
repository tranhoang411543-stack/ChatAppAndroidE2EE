package com.chatapp.android.data;

import android.app.job.JobScheduler;
import android.content.Context;

/** Cancels delivery jobs left by older app versions. */
final class OutboxJobScheduler {
    private static final int JOB_ID_PREFIX = 0x43000000;

    private OutboxJobScheduler() {
    }

    static void cancel(Context context, String accountId) {
        if (context == null || accountId == null || accountId.isBlank()) return;
        JobScheduler scheduler = context.getApplicationContext().getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        int jobId = JOB_ID_PREFIX | (accountId.hashCode() & 0x00ffffff);
        scheduler.cancel(jobId);
    }

}
