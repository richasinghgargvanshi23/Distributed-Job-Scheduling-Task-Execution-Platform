package com.jobscheduler.controlplane.job;

import com.jobscheduler.common.domain.JobType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import tools.jackson.databind.JsonNode;

record SubmitJobRequest(
        @NotBlank @Size(max = 150) @PlainText String name,
        @NotNull JobType type,
        @NotNull @Schema(implementation = Object.class) JsonNode payload,
        @Min(0) @Max(9) Integer priority,
        Instant runAt,
        @Min(0) @Max(LONGEST_DELAY_SECONDS) Integer delaySeconds,
        @Min(1) @Max(900) Integer timeoutSeconds,
        @Valid RetryRequest retry,
        @Size(min = 1, max = 200) @PlainText String concurrencyKey) {

    static final int LONGEST_DELAY_SECONDS = 31_536_000;
}
