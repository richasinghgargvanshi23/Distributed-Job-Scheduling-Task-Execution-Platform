package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import com.jobscheduler.common.repository.ScheduleSummary;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;

record SchedulePageResponse(List<Item> items, int page, int size, long totalItems) {

    /** Leaves out the job, whose payload can be large. */
    record Item(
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
            Instant createdAt,
            Instant updatedAt,
            long version) {

        static Item from(ScheduleSummary schedule) {
            return new Item(schedule.id(), schedule.ownerId(), schedule.name(), schedule.cronExpression(),
                    schedule.intervalSeconds(), schedule.timezone(), schedule.overlapPolicy(),
                    schedule.misfirePolicy(), schedule.enabled(), schedule.nextFireAt(), schedule.lastFiredAt(),
                    schedule.createdAt(), schedule.updatedAt(), schedule.version());
        }
    }

    static SchedulePageResponse from(Page<ScheduleSummary> page) {
        return new SchedulePageResponse(page.getContent().stream().map(Item::from).toList(),
                page.getNumber(), page.getSize(), page.getTotalElements());
    }
}
