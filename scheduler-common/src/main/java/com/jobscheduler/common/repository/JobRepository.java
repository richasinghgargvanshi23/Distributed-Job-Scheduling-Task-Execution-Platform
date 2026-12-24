package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.Job;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Extends the bare {@link Repository} so that no hard delete is available. Every operation that a user can trigger
 * to change a job names the owner in its condition.
 */
public interface JobRepository extends Repository<Job, UUID>, JobInsertion, JobSearch {

    /** For administrators and internal use: ignores ownership and includes soft-deleted jobs. */
    Optional<Job> findById(UUID id);

    Optional<Job> findByIdAndOwnerIdAndDeletedAtIsNull(UUID id, UUID ownerId);

    Optional<Job> findByOwnerIdAndIdempotencyKeyAndDeletedAtIsNull(UUID ownerId, String idempotencyKey);

    /** Locks the row until the transaction ends, so that a user edit cannot interleave with a state change. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id and j.ownerId = :ownerId and j.deletedAt is null")
    Optional<Job> findForUpdate(UUID id, UUID ownerId);

    @Query("""
            select count(j) > 0 from Job j
            where j.scheduleId = :scheduleId
              and j.status in (SCHEDULED, QUEUED, RUNNING, RETRY_WAIT)
            """)
    boolean existsUnfinished(UUID scheduleId);

    /** Writes pending edits to the database now, inside the current transaction. */
    void flush();

    /** The clock that decides when jobs are due. */
    @Query(nativeQuery = true, value = "SELECT now()")
    Instant currentTime();

    /** @return 1 if the job was cancelled, 0 if it has started or finished, or is not a visible job of this owner */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE jobs
            SET status = 'CANCELLED',
                finished_at = now(),
                updated_at = now()
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND deleted_at IS NULL
              AND status IN ('SCHEDULED', 'QUEUED', 'RETRY_WAIT')
            """)
    int cancel(UUID jobId, UUID ownerId);

    /** @return 1 if the job was deleted, 0 if it is unfinished or is not a visible job of this owner */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE jobs
            SET deleted_at = now(),
                deleted_by = :ownerId,
                updated_at = now()
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND deleted_at IS NULL
              AND status IN ('SUCCEEDED', 'DEAD', 'CANCELLED')
            """)
    int softDelete(UUID jobId, UUID ownerId);
}
