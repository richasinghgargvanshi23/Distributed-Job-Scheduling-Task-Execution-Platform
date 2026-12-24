package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import java.time.Instant;
import java.util.UUID;

/** A schedule without its job template, which can be large. */
public record ScheduleSummary(
        UUID id,
        UUID ownerId,
        String name,
        String cronExpression,
        Integer intervalSeconds,
        String timezone,
        OverlapPolicy overlapPolicy,
        MisfirePolicy misfirePolicy,
        boolean enabled,
        Instant nextFireAt,
        Instant lastFiredAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {
}
