package com.jobscheduler.controlplane.dispatch;

/** What is known about a message after publishing it. Only CONFIRMED means that the queue has stored it. */
enum PublishOutcome {
    CONFIRMED,
    /** No queue is bound for it. The broker also confirms such a message, but discards it. */
    UNROUTABLE,
    /** The broker refused it, for example because the queue is full, or the connection was lost before the confirm. */
    REJECTED,
    /** No answer in time. The message may or may not have arrived. */
    TIMED_OUT,
    /** It could not be sent. */
    NOT_SENT
}
