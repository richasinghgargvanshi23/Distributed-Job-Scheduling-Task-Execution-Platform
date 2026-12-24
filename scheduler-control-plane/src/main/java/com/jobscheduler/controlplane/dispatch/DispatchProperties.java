package com.jobscheduler.controlplane.dispatch;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param batchSize      the most jobs to select and publish together
 * @param maxQueued      the most jobs to keep QUEUED; jobs beyond it stay in the database, where users can edit them
 * @param confirmTimeout how long to wait for the broker to confirm a batch
 */
@ConfigurationProperties("jobscheduler.dispatch")
public record DispatchProperties(int batchSize, int maxQueued, Duration confirmTimeout) {
}
