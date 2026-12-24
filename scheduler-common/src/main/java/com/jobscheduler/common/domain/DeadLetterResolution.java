package com.jobscheduler.common.domain;

public enum DeadLetterResolution {
    REQUEUED,
    DISMISSED,
    JOB_DELETED
}
