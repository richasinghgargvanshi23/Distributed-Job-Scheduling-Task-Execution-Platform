package com.jobscheduler.worker.handler;

import java.time.Duration;
import java.util.UUID;

/**
 * @param attempt from 1
 * @param timeout after which the handler's thread is interrupted; for calls that do not react to that
 */
public record JobContext(UUID jobId, UUID ownerId, int attempt, Duration timeout) {
}
