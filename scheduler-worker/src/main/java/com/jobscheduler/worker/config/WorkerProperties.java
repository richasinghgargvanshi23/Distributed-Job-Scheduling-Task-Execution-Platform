package com.jobscheduler.worker.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param capacity        jobs that run at the same time
 * @param prefetchPerSlot messages that the broker hands over for each of them before they are acknowledged
 */
@Validated
@ConfigurationProperties("jobscheduler.worker")
public record WorkerProperties(
        boolean autoStartup,
        @Min(1) @Max(200) int capacity,
        @Min(1) @Max(100) int prefetchPerSlot,
        @NotNull Duration leaseDuration,
        @NotNull Duration heartbeatInterval,
        @NotNull Duration drainTimeout,
        @NotNull Duration interruptGrace,
        @NotNull Duration databaseRetryDelay) {

    public WorkerProperties {
        // One renewal may fail or be late without the lease running out.
        if (leaseDuration != null && heartbeatInterval != null
                && leaseDuration.compareTo(heartbeatInterval.multipliedBy(3)) < 0) {
            throw new IllegalArgumentException("lease-duration must be at least three times heartbeat-interval");
        }
    }
}
