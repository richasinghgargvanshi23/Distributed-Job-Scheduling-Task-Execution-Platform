package com.jobscheduler.controlplane.job;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.jobscheduler.common.domain.Job;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.domain.RetryPolicy;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

/** Everything a user may know about a job. Dispatch, lease and hashing details stay internal. */
record JobResponse(
        UUID id,
        UUID ownerId,
        UUID scheduleId,
        Instant scheduledFor,
        String name,
        JobType type,
        @JsonRawValue @Schema(implementation = Object.class) String payload,
        int priority,
        JobStatus status,
        Instant nextRunAt,
        int timeoutSeconds,
        RetryPolicy retry,
        int attempt,
        int attemptLimit,
        String idempotencyKey,
        String concurrencyKey,
        String correlationId,
        UUID workerId,
        @JsonRawValue @Schema(implementation = Object.class) String result,
        String lastError,
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant finishedAt,
        long version,
        @JsonInclude(JsonInclude.Include.NON_NULL) Instant deletedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) UUID deletedBy) {

    static JobResponse from(Job job) {
        return new JobResponse(job.getId(), job.getOwnerId(), job.getScheduleId(), job.getScheduledFor(),
                job.getName(), job.getType(), job.getPayload(), job.getPriority(), job.getStatus(),
                job.getNextRunAt(), job.getTimeoutSeconds(), job.getRetryPolicy(), job.getAttempt(),
                job.getAttemptLimit(), job.getIdempotencyKey(), job.getConcurrencyKey(), job.getCorrelationId(),
                job.getWorkerId(), job.getResult(), job.getLastError(), job.getCreatedAt(), job.getUpdatedAt(),
                job.getStartedAt(), job.getFinishedAt(), job.getVersion(), job.getDeletedAt(), job.getDeletedBy());
    }
}
