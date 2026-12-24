package com.jobscheduler.worker.execution;

import com.jobscheduler.common.domain.RetryPolicy;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * An attempt that this worker owns. Job, worker and attempt together identify it: every later write names all three,
 * so it has no effect once the job has moved on.
 *
 * @param exclusive whether the job has a concurrency key, so that no other job with that key may run meanwhile
 * @param waitedSeconds time from when the job was due until it was claimed
 */
public record ClaimedJob(
        UUID jobId,
        UUID workerId,
        int attempt,
        UUID ownerId,
        String type,
        String payload,
        int timeoutSeconds,
        int maxAttempts,
        long backoffInitialMs,
        BigDecimal backoffMultiplier,
        long backoffMaxMs,
        boolean exclusive,
        double waitedSeconds) {

    RetryPolicy retryPolicy() {
        return new RetryPolicy(maxAttempts, backoffInitialMs, backoffMultiplier, backoffMaxMs);
    }
}
