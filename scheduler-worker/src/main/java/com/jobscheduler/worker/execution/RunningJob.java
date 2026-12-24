package com.jobscheduler.worker.execution;

/** A job on the thread that executes it. Makes sure that an interrupt reaches the handler and nothing after it. */
final class RunningJob {

    /** Why a handler was interrupted. The first reason counts. */
    enum Interrupt {
        TIMEOUT,
        SHUTDOWN,
        LEASE_LOST
    }

    private final ClaimedJob job;
    private final Thread thread = Thread.currentThread();
    private boolean handlerActive = true;
    private Interrupt interrupt;
    private volatile long leaseStart;

    RunningJob(ClaimedJob job, long leaseStart) {
        this.job = job;
        this.leaseStart = leaseStart;
    }

    ClaimedJob job() {
        return job;
    }

    /** @param start the time just before the renewal was requested, so that the lease ends later than assumed here */
    void leaseRenewed(long start) {
        leaseStart = start;
    }

    /** @return nanoseconds since the lease was last known to begin */
    long leaseAge() {
        return System.nanoTime() - leaseStart;
    }

    /** @return whether the handler was still at work and had not been interrupted before */
    synchronized boolean interrupt(Interrupt reason) {
        if (!handlerActive || interrupt != null) {
            return false;
        }
        interrupt = reason;
        thread.interrupt();
        return true;
    }

    /**
     * Called by the executing thread when the handler has returned.
     *
     * @return why the handler had been interrupted, or null if it had not
     */
    synchronized Interrupt handlerReturned() {
        handlerActive = false;
        // Recording the outcome uses the same thread and must not see the interrupt.
        Thread.interrupted();
        return interrupt;
    }

    /** Whether the handler goes on although its time is up. Its thread cannot be used for anything else. */
    synchronized boolean isStuck() {
        return handlerActive && interrupt == Interrupt.TIMEOUT;
    }
}
