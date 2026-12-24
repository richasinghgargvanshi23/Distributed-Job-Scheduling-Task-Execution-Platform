package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.domain.RetryPolicy;
import java.time.Instant;
import java.util.UUID;

/**
 * Values for a new job.
 *
 * @param scheduleId     null unless a schedule created the job
 * @param scheduledFor   planned time of the schedule firing, null unless a schedule created the job
 * @param payload        JSON text
 * @param runAt          null to run immediately, according to the database clock
 * @param idempotencyKey null if the caller did not supply one
 * @param requestHash    required when an idempotency key is given
 * @param concurrencyKey null if the job may run alongside any other
 */
public record NewJob(
        UUID ownerId,
        UUID scheduleId,
        Instant scheduledFor,
        String name,
        JobType type,
        String payload,
        int priority,
        Instant runAt,
        int timeoutSeconds,
        RetryPolicy retryPolicy,
        String idempotencyKey,
        String requestHash,
        String concurrencyKey,
        String correlationId) {
}
