package com.jobscheduler.controlplane.dispatch;

import java.util.UUID;

/** A job that was moved to QUEUED, with what its message will need. */
record SelectedJob(UUID id, UUID dispatchId, int priority, String correlationId) {
}
