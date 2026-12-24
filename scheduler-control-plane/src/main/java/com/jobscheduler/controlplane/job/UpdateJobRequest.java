package com.jobscheduler.controlplane.job;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import tools.jackson.databind.JsonNode;

/** Fields that are absent or null stay unchanged. */
record UpdateJobRequest(
        @NotNull Long version,
        @Size(max = 150) @PlainText @Pattern(regexp = ".*\\S.*", message = "must not be blank") String name,
        @Schema(implementation = Object.class) JsonNode payload,
        @Min(0) @Max(9) Integer priority,
        Instant runAt,
        @Min(0) @Max(SubmitJobRequest.LONGEST_DELAY_SECONDS) Integer delaySeconds,
        @Min(1) @Max(900) Integer timeoutSeconds,
        @Valid RetryRequest retry) {
}
