package com.jobscheduler.controlplane.worker;

import com.jobscheduler.common.domain.WorkerStatus;
import java.time.Instant;
import java.util.UUID;

/** @param runningJobs jobs that the worker holds at the moment, of at most {@code capacity} */
record WorkerResponse(
        UUID id,
        String hostname,
        WorkerStatus status,
        int capacity,
        int runningJobs,
        Instant startedAt,
        Instant lastHeartbeatAt,
        Instant stoppedAt) {
}
