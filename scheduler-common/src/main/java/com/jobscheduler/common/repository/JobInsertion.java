package com.jobscheduler.common.repository;

import java.util.Optional;
import java.util.UUID;

public interface JobInsertion {

    /**
     * Inserts a job in state SCHEDULED unless its idempotency key or schedule firing already exists.
     * A conflict does not abort the surrounding transaction, which is required.
     *
     * @return the new job's ID, or empty if a conflicting job exists
     */
    Optional<UUID> insertIfAbsent(NewJob job);
}
