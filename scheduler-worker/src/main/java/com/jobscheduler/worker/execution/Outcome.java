package com.jobscheduler.worker.execution;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.domain.ExecutionStatus;
import java.time.Duration;

/**
 * How an attempt ended.
 *
 * @param result    JSON, only for an attempt that succeeded
 * @param error     shown to the job's owner
 * @param retryable whether another attempt could succeed
 */
record Outcome(ExecutionStatus status, String result, String error, boolean retryable, Duration duration) {

    private static final int MAX_ERROR_LENGTH = 4000;

    /** Why the job is DEAD, if this was its last attempt. */
    DeadLetterReason deadLetterReason() {
        return retryable ? DeadLetterReason.ATTEMPTS_EXHAUSTED : DeadLetterReason.NON_RETRYABLE;
    }

    static Outcome succeeded(String result, Duration duration) {
        return new Outcome(ExecutionStatus.SUCCEEDED, result, null, false, duration);
    }

    static Outcome failed(String error, boolean retryable, Duration duration) {
        // PostgreSQL does not store null characters.
        String text = error.replace('\0', '\uFFFD');
        return new Outcome(ExecutionStatus.FAILED, null,
                text.substring(0, Math.min(text.length(), MAX_ERROR_LENGTH)), retryable, duration);
    }

    static Outcome timedOut(int timeoutSeconds, Duration duration) {
        return new Outcome(ExecutionStatus.TIMED_OUT, null,
                "The job did not finish within " + timeoutSeconds + " seconds", true, duration);
    }

    static Outcome interrupted(String reason, Duration duration) {
        return new Outcome(ExecutionStatus.INTERRUPTED, null, reason, true, duration);
    }
}
