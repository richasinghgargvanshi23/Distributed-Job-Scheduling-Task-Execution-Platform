package com.jobscheduler.worker.execution;

/** What to tell the broker about a message. */
public enum Handling {
    /** The outcome is recorded, or the message was out of date. */
    ACKNOWLEDGE,
    /** The job failed for good; its message goes to the dead-letter queue. */
    REJECT,
    /** The outcome could not be recorded before the worker stopped. */
    RETURN
}
