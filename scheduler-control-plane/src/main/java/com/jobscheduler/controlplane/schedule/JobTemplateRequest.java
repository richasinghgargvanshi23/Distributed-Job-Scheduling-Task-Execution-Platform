package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.controlplane.job.JobRules;
import com.jobscheduler.controlplane.job.PlainText;
import com.jobscheduler.controlplane.job.RetryRequest;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

record JobTemplateRequest(
        @Size(max = 150) @PlainText @Pattern(regexp = ".*\\S.*", message = "must not be blank") String name,
        @NotNull JobType type,
        @NotNull @Schema(implementation = Object.class) JsonNode payload,
        @Min(0) @Max(9) Integer priority,
        @Min(1) @Max(900) Integer timeoutSeconds,
        @Valid RetryRequest retry,
        @Size(min = 1, max = 200) @PlainText String concurrencyKey) {

    JobTemplate toTemplate() {
        return new JobTemplate(name, type, payload,
                priority == null ? JobRules.DEFAULT_PRIORITY : priority,
                timeoutSeconds == null ? JobRules.DEFAULT_TIMEOUT_SECONDS : timeoutSeconds,
                RetryRequest.apply(retry, RetryRequest.DEFAULTS, "job.retry"),
                concurrencyKey);
    }
}
