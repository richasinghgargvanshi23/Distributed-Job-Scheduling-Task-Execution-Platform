package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.JobSchedule;
import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import java.time.Instant;
import java.util.UUID;

/** @param nextFireAt null while the schedule is paused */
record ScheduleResponse(
        UUID id,
        UUID ownerId,
        String name,
        String cron,
        Integer intervalSeconds,
        String timezone,
        OverlapPolicy overlapPolicy,
        MisfirePolicy misfirePolicy,
        boolean enabled,
        Instant nextFireAt,
        Instant lastFiredAt,
        JobTemplate job,
        Instant createdAt,
        Instant updatedAt,
        long version) {

    static ScheduleResponse from(JobSchedule schedule, JobTemplate job) {
        return new ScheduleResponse(schedule.getId(), schedule.getOwnerId(), schedule.getName(),
                schedule.getCronExpression(), schedule.getIntervalSeconds(), schedule.getTimezone(),
                schedule.getOverlapPolicy(), schedule.getMisfirePolicy(), schedule.isEnabled(),
                schedule.getNextFireAt(), schedule.getLastFiredAt(), job, schedule.getCreatedAt(),
                schedule.getUpdatedAt(), schedule.getVersion());
    }
}
