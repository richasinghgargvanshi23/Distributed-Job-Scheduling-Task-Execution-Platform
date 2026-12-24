package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.domain.RetryPolicy;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;

/**
 * The job that a schedule creates, as stored in {@code job_schedules.job_template}. Defaults are resolved before
 * storing, so changing them later does not alter existing schedules.
 *
 * @param name null to use the schedule's name
 */
record JobTemplate(
        String name,
        JobType type,
        @Schema(implementation = Object.class) JsonNode payload,
        int priority,
        int timeoutSeconds,
        RetryPolicy retry,
        String concurrencyKey) {
}
