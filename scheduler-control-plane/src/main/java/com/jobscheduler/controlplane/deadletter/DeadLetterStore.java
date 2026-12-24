package com.jobscheduler.controlplane.deadletter;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.domain.DeadLetterResolution;
import com.jobscheduler.common.domain.JobStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads dead letters together with their jobs, and changes the state of both. */
@Repository
class DeadLetterStore {

    private static final String SELECT = """
            SELECT d.*, j.owner_id, j.name, j.type, j.status
            FROM dead_letters d
            LEFT JOIN jobs j ON j.id = d.job_id
            """;

    private static final String FILTER = """
            WHERE (d.resolved_at IS NOT NULL) = :resolved
              AND (CAST(:reason AS varchar) IS NULL OR d.reason = :reason)
              AND (CAST(:jobId AS uuid) IS NULL OR d.job_id = :jobId)
            """;

    private static final String RESOLVE = """
            UPDATE dead_letters
            SET resolved_at = now(),
                resolved_by = :userId,
                resolution = :resolution
            WHERE id = :id
              AND resolved_at IS NULL
            """;

    /** Raises the limit instead of resetting the attempts, which must never decrease. */
    private static final String REQUEUE_JOB = """
            UPDATE jobs
            SET status = 'SCHEDULED',
                attempt_limit = attempt + max_attempts,
                next_run_at = now(),
                finished_at = NULL,
                dispatch_id = NULL,
                queued_at = NULL,
                published_at = NULL,
                updated_at = now()
            WHERE id = :jobId
              AND status = 'DEAD'
              AND deleted_at IS NULL
            """;

    private final JdbcClient jdbc;

    DeadLetterStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param reason null for every reason
     * @param jobId  null for every job
     */
    DeadLetterPageResponse list(boolean resolved, DeadLetterReason reason, UUID jobId, int page, int size) {
        String reasonName = reason == null ? null : reason.name();
        List<DeadLetterResponse> items = jdbc.sql(SELECT + FILTER
                        + "ORDER BY d.created_at DESC, d.id DESC LIMIT :size OFFSET :offset")
                .param("resolved", resolved)
                .param("reason", reasonName)
                .param("jobId", jobId)
                .param("size", size)
                .param("offset", (long) page * size)
                .query((row, number) -> map(row, false)).list();
        long total = jdbc.sql("SELECT count(*) FROM dead_letters d " + FILTER)
                .param("resolved", resolved)
                .param("reason", reasonName)
                .param("jobId", jobId)
                .query(Long.class).single();
        return new DeadLetterPageResponse(items, page, size, total);
    }

    Optional<DeadLetterResponse> find(UUID id) {
        return jdbc.sql(SELECT + "WHERE d.id = :id").param("id", id)
                .query((row, number) -> map(row, true)).optional();
    }

    /** Jobs are always locked before their dead letters, so that deleting and requeueing cannot deadlock. */
    void lockJob(UUID jobId) {
        jdbc.sql("SELECT id FROM jobs WHERE id = :jobId FOR UPDATE").param("jobId", jobId).query(UUID.class).single();
    }

    /** @return false if it was resolved before */
    boolean resolve(UUID id, UUID userId, DeadLetterResolution resolution) {
        return jdbc.sql(RESOLVE)
                .param("id", id)
                .param("userId", userId)
                .param("resolution", resolution.name())
                .update() == 1;
    }

    /** @return false if the job is no longer DEAD */
    boolean requeueJob(UUID jobId) {
        return jdbc.sql(REQUEUE_JOB).param("jobId", jobId).update() == 1;
    }

    private static DeadLetterResponse map(ResultSet row, boolean withMessage) throws SQLException {
        UUID jobId = row.getObject("job_id", UUID.class);
        String resolution = row.getString("resolution");
        return new DeadLetterResponse(
                row.getObject("id", UUID.class),
                DeadLetterReason.valueOf(row.getString("reason")),
                row.getString("detail"),
                row.getObject("attempt", Integer.class),
                jobId == null ? null : new DeadLetterResponse.JobReference(jobId,
                        row.getObject("owner_id", UUID.class), row.getString("name"), row.getString("type"),
                        JobStatus.valueOf(row.getString("status"))),
                withMessage ? row.getString("raw_message") : null,
                instant(row, "created_at"),
                instant(row, "resolved_at"),
                row.getObject("resolved_by", UUID.class),
                resolution == null ? null : DeadLetterResolution.valueOf(resolution));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
}
