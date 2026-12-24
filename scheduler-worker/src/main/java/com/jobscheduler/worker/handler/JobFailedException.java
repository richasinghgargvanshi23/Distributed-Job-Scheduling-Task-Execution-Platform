package com.jobscheduler.worker.handler;

/** An expected failure. The message is shown to the job's owner. */
public class JobFailedException extends Exception {

    private static final long serialVersionUID = 1L;

    private final boolean retryable;

    private JobFailedException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    static JobFailedException retryable(String message) {
        return new JobFailedException(message, true);
    }

    static JobFailedException permanent(String message) {
        return new JobFailedException(message, false);
    }

    public boolean isRetryable() {
        return retryable;
    }
}
