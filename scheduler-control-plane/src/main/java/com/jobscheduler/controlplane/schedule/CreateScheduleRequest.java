package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import com.jobscheduler.controlplane.job.PlainText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

record CreateScheduleRequest(
        @NotBlank @Size(max = 100) @PlainText String name,
        @Size(max = 120) @PlainText String cron,
        @Min(ScheduleTrigger.SHORTEST_INTERVAL_SECONDS) @Max(LONGEST_INTERVAL_SECONDS) Integer intervalSeconds,
        String timezone,
        OverlapPolicy overlapPolicy,
        MisfirePolicy misfirePolicy,
        @NotNull @Valid JobTemplateRequest job) {

    static final int LONGEST_INTERVAL_SECONDS = 31_536_000;
    static final String DEFAULT_TIMEZONE = "UTC";
}
