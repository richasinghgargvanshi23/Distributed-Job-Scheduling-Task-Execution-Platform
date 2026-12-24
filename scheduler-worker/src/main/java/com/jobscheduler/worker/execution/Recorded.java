package com.jobscheduler.worker.execution;

/** What became of an outcome that a worker reported. */
enum Recorded {
    /** The job succeeded or waits for its next attempt. */
    FINISHED,
    /** The job failed for good. */
    DEAD,
    /** The attempt no longer belonged to the worker, so nothing was changed. */
    DISCARDED
}
