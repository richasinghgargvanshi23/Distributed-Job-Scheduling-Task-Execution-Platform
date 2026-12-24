package com.jobscheduler.controlplane.deadletter;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.domain.DeadLetterResolution;
import com.jobscheduler.common.domain.JobStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * @param job        null for a malformed message, which names no job
 * @param rawMessage the content of a malformed message; left out of lists
 */
record DeadLetterResponse(
        UUID id,
        DeadLetterReason reason,
        String detail,
        Integer attempt,
        JobReference job,
        @JsonInclude(JsonInclude.Include.NON_NULL) String rawMessage,
        Instant createdAt,
        Instant resolvedAt,
        UUID resolvedBy,
        DeadLetterResolution resolution) {

    /** @param status the current one, which differs from DEAD once the job has been requeued */
    record JobReference(UUID id, UUID ownerId, String name, String type, JobStatus status) {
    }
}
