package com.jobscheduler.common.payload;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record DataProcessingPayload(
        @NotNull @Min(1) @Max(1_000_000) Integer records,
        @NotNull Long seed) implements JobPayload {
}
