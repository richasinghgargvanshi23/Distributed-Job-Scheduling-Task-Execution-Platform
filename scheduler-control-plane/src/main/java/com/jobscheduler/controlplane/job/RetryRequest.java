package com.jobscheduler.controlplane.job;

import com.jobscheduler.common.domain.RetryPolicy;
import com.jobscheduler.controlplane.error.InvalidRequestException;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** Retry settings. Absent values keep the default, or the current value when updating. */
public record RetryRequest(
        @Min(1) @Max(20) Integer maxAttempts,
        @Min(0) @Max(LONGEST_DELAY_MS) Long initialDelayMs,
        @DecimalMin("1") @DecimalMax("10") @Digits(integer = 2, fraction = 2) BigDecimal multiplier,
        @Min(0) @Max(LONGEST_DELAY_MS) Long maxDelayMs) {

    static final long LONGEST_DELAY_MS = 86_400_000;
    public static final RetryPolicy DEFAULTS = new RetryPolicy(3, 1_000, new BigDecimal("2.00"), 300_000);

    /** @param path where the settings stand in the request, for error messages */
    public static RetryPolicy apply(RetryRequest request, RetryPolicy base, String path) {
        if (request == null) {
            return base;
        }
        long initialDelay = request.initialDelayMs == null ? base.initialDelayMs() : request.initialDelayMs;
        // Raising only the initial delay should not fail because of a limit that the caller never mentioned.
        long maxDelay = request.maxDelayMs == null
                ? Math.max(base.maxDelayMs(), initialDelay) : request.maxDelayMs;
        if (maxDelay < initialDelay) {
            throw new InvalidRequestException(path + ".maxDelayMs", "must not be less than initialDelayMs");
        }
        return new RetryPolicy(
                request.maxAttempts == null ? base.maxAttempts() : request.maxAttempts,
                initialDelay,
                request.multiplier == null
                        ? base.multiplier() : request.multiplier.setScale(2, RoundingMode.UNNECESSARY),
                maxDelay);
    }
}
