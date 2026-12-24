package com.jobscheduler.common.messaging;

import java.util.UUID;

/**
 * Tells a worker that a job is ready. It is only a hint: the right to run the job comes from claiming it in the
 * database, which fails unless the dispatch ID is still current.
 */
public record JobMessage(UUID jobId, UUID dispatchId, String correlationId) {
}
