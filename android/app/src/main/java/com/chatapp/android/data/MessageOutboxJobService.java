package com.chatapp.android.data;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Consumes jobs persisted by older versions without sending their queued messages. */
public final class MessageOutboxJobService extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
