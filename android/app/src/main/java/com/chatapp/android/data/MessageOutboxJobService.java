package com.chatapp.android.data;

import android.app.job.JobParameters;
import android.app.job.JobService;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.SecureSessionStore;

import java.util.HashMap;
import java.util.Map;

/** Process-independent, network-constrained recovery for encrypted text packets in Room. */
public final class MessageOutboxJobService extends JobService {
    private final Map<Integer, RunningJob> runningJobs = new HashMap<>();

    @Override
    public boolean onStartJob(JobParameters params) {
        String accountId = params.getExtras().getString("account_id");
        if (accountId == null || accountId.isBlank()) return false;

        SecureSessionStore sessions = new SecureSessionStore(this);
        Session active = sessions.readOrNull();
        if (active == null || !accountId.equals(active.userId().toString())) return false;

        ApiClient api = new ApiClient(this, sessions);
        ChatRepository repository;
        try {
            repository = new ChatRepository(this, api);
        } catch (RuntimeException exception) {
            api.close();
            return false;
        }
        RunningJob running = new RunningJob(params, repository, api);
        synchronized (runningJobs) {
            runningJobs.put(params.getJobId(), running);
        }
        repository.flushOutbox(accountId, new ChatRepository.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                finish(params.getJobId(), running, false);
            }

            @Override
            public void onFailure(Exception failure) {
                boolean retry = failure instanceof ApiClient.ApiFailure apiFailure
                        && ("NO_NETWORK".equals(apiFailure.code())
                        || "NETWORK_OR_PROTOCOL_ERROR".equals(apiFailure.code())
                        || "OUTBOX_RETRY_DEFERRED".equals(apiFailure.code()));
                finish(params.getJobId(), running, retry);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        synchronized (runningJobs) {
            RunningJob running = runningJobs.get(params.getJobId());
            if (running != null) running.stopped = true;
        }
        return true;
    }

    private void finish(int jobId, RunningJob expected, boolean reschedule) {
        RunningJob running;
        synchronized (runningJobs) {
            running = runningJobs.get(jobId);
            if (running == expected) runningJobs.remove(jobId);
        }
        expected.repository.close();
        expected.api.close();
        if (running == expected && !expected.stopped) jobFinished(expected.params, reschedule);
    }

    private static final class RunningJob {
        private final JobParameters params;
        private final ChatRepository repository;
        private final ApiClient api;
        private volatile boolean stopped;

        private RunningJob(JobParameters params, ChatRepository repository, ApiClient api) {
            this.params = params;
            this.repository = repository;
            this.api = api;
        }
    }
}
