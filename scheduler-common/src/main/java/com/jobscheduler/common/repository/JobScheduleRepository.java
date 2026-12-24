package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.JobSchedule;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface JobScheduleRepository extends JpaRepository<JobSchedule, UUID> {

    Optional<JobSchedule> findByIdAndOwnerId(UUID id, UUID ownerId);

    Page<ScheduleSummary> findByOwnerId(UUID ownerId, Pageable pageable);

    /** For administrators: ignores ownership. */
    Page<ScheduleSummary> findAllBy(Pageable pageable);

    /** Waits for a firing in progress, so that a user's change cannot overwrite the time it stores. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from JobSchedule s where s.id = :id and s.ownerId = :ownerId")
    Optional<JobSchedule> findForUpdate(UUID id, UUID ownerId);

    /** Returns schedules that appear due, longest overdue first. {@link #lockDue} decides. */
    @Query(nativeQuery = true, value = """
            SELECT id
            FROM job_schedules
            WHERE enabled
              AND next_fire_at <= now()
            ORDER BY next_fire_at, id
            """)
    List<UUID> findDueIds();

    /**
     * Locks a schedule for firing until the transaction ends.
     *
     * @return empty if another instance is firing it or has fired it, or if it was paused or deleted
     */
    @Query(nativeQuery = true, value = """
            SELECT *
            FROM job_schedules
            WHERE id = :id
              AND enabled
              AND next_fire_at <= now()
            FOR UPDATE SKIP LOCKED
            """)
    Optional<JobSchedule> lockDue(UUID id);

    /**
     * Stores the next firing time. It leaves the version alone, because a firing is not an edit and must not make the
     * version that a user has read stale.
     *
     * @param fired whether a job was created
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE job_schedules
            SET next_fire_at = :nextFireAt,
                last_fired_at = CASE WHEN :fired THEN now() ELSE last_fired_at END,
                updated_at = now()
            WHERE id = :id
            """)
    int advance(UUID id, Instant nextFireAt, boolean fired);
}
