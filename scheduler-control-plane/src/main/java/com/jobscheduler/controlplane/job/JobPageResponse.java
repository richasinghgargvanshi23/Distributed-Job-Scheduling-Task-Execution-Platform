package com.jobscheduler.controlplane.job;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.repository.JobSummary;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;

record JobPageResponse(List<Item> items, int page, int size, long totalItems) {

    /** Leaves out payload and result, which can be large. */
    record Item(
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
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant deletedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID deletedBy) {

        static Item from(JobSummary job) {
            return new Item(job.id(), job.ownerId(), job.scheduleId(), job.name(), job.type(), job.priority(),
                    job.status(), job.attempt(), job.nextRunAt(), job.createdAt(), job.finishedAt(), job.version(),
                    job.deletedAt(), job.deletedBy());
        }
    }

    static JobPageResponse from(Page<JobSummary> page) {
        return new JobPageResponse(page.getContent().stream().map(Item::from).toList(),
                page.getNumber(), page.getSize(), page.getTotalElements());
    }
}
