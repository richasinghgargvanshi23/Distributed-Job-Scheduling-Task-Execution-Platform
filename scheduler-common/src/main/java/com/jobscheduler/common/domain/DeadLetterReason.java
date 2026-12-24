package com.jobscheduler.common.domain;

public enum DeadLetterReason {
    ATTEMPTS_EXHAUSTED,
    NON_RETRYABLE,
    DELIVERY_LIMIT,
    MALFORMED_MESSAGE
}
