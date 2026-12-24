package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.JobType;
import java.time.Instant;
import java.util.UUID;

/** A job without its payload and result, which can be large. */
public record JobSummary(
        UUID id,
        UUID ownerId,
        UUID scheduleId,
        String name,
        JobType type,
        int priority,
        JobStatus status,
        int attempt,
        Instant nextRunAt,
        Instant createdAt,
        Instant finishedAt,
        long version,
        Instant deletedAt,
        UUID deletedBy) {
}
