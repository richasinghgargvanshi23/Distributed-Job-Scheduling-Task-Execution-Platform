package com.jobscheduler.common.payload;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Work with chosen behaviour, for demonstrations and tests.
 *
 * @param durationMs       how long each attempt takes
 * @param failUntilAttempt attempts before this one fail; absent if every attempt succeeds
 * @param ignoreInterrupt  true to keep running when interrupted; absent means false
 */
public record SimulatedPayload(
        @NotNull @Min(0) @Max(900_000) Integer durationMs,
        @Min(1) @Max(100) Integer failUntilAttempt,
        Boolean ignoreInterrupt) implements JobPayload {
}
