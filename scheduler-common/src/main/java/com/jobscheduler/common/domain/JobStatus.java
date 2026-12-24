package com.jobscheduler.common.domain;

public enum JobStatus {
    SCHEDULED,
    QUEUED,
    RUNNING,
    RETRY_WAIT,
    SUCCEEDED,
    DEAD,
    CANCELLED
}
