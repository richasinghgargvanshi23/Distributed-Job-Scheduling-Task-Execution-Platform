package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.controlplane.job.PlainText;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

record PreviewRequest(
        @Size(max = 120) @PlainText String cron,
        @Min(ScheduleTrigger.SHORTEST_INTERVAL_SECONDS) @Max(CreateScheduleRequest.LONGEST_INTERVAL_SECONDS)
        Integer intervalSeconds,
        String timezone) {
}
