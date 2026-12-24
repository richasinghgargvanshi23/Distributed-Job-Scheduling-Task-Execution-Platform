package com.jobscheduler.common.retry;

import com.jobscheduler.common.domain.RetryPolicy;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Exponential backoff between the attempts of a job. */
public final class Backoff {

    private static final double JITTER = 0.2;

    private Backoff() {
    }

    /**
     * @param attempt the attempt that failed, from 1
     * @return the pause before the next attempt, varied at random so that jobs which failed together do not all
     *         return together
     */
    public static Duration afterAttempt(int attempt, RetryPolicy policy) {
        return afterAttempt(attempt, policy, ThreadLocalRandom.current().nextDouble(-1, 1));
    }

    /** @param variation from -1 (20 percent shorter) to 1 (20 percent longer) */
    static Duration afterAttempt(int attempt, RetryPolicy policy, double variation) {
        double delay = policy.initialDelayMs() * Math.pow(policy.multiplier().doubleValue(), attempt - 1);
        double limited = Math.min(delay, policy.maxDelayMs());
        return Duration.ofMillis(Math.round(limited * (1 + JITTER * variation)));
    }
}
