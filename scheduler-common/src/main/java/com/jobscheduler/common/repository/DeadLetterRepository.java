package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.DeadLetter;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/** Extends the bare {@link Repository} so that no hard delete is available. */
public interface DeadLetterRepository extends Repository<DeadLetter, UUID> {

    List<DeadLetter> findByJobIdOrderByCreatedAt(UUID jobId);

    /** Closes a deleted job's open dead letters. Call it in the transaction that deletes the job. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE dead_letters
            SET resolved_at = now(),
                resolved_by = :userId,
                resolution = 'JOB_DELETED'
            WHERE job_id = :jobId
              AND resolved_at IS NULL
            """)
    int resolveForDeletedJob(UUID jobId, UUID userId);
}
