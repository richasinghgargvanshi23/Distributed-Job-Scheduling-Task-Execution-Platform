package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import com.jobscheduler.controlplane.job.PlainText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Fields that are absent or null stay unchanged. The job is replaced as a whole. */
record UpdateScheduleRequest(
        @NotNull Long version,
        @Size(max = 100) @PlainText @Pattern(regexp = ".*\\S.*", message = "must not be blank") String name,
        @Size(max = 120) @PlainText String cron,
        @Min(ScheduleTrigger.SHORTEST_INTERVAL_SECONDS) @Max(CreateScheduleRequest.LONGEST_INTERVAL_SECONDS)
        Integer intervalSeconds,
        String timezone,
        OverlapPolicy overlapPolicy,
        MisfirePolicy misfirePolicy,
        @Valid JobTemplateRequest job) {
}
