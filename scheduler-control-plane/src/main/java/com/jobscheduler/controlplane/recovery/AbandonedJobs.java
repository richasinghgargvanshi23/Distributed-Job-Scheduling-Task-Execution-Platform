package com.jobscheduler.controlplane.recovery;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.domain.ExecutionStatus;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.RetryPolicy;
import com.jobscheduler.common.retry.Backoff;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** RUNNING jobs whose worker has let the lease or the deadline pass. */
@Repository
class AbandonedJobs {

    private static final String IS_ABANDONED = """
            status = 'RUNNING'
              AND (lease_expires_at < now() OR deadline_at < now())
            """;

    private static final String FIND = "SELECT id FROM jobs WHERE " + IS_ABANDONED
            + "ORDER BY lease_expires_at LIMIT 1000";

    /** Checks the condition again, because the worker may have renewed the lease or finished in the meantime. */
    private static final String LOCK = """
            SELECT worker_id, attempt, attempt_limit, lease_expires_at < now() AS lease_expired,
                   max_attempts, backoff_initial_ms, backoff_multiplier, backoff_max_ms
            FROM jobs
            WHERE id = :id
              AND
            """ + IS_ABANDONED + "FOR UPDATE SKIP LOCKED";

    private static final String RELEASE = """
            UPDATE jobs
            SET status = :status,
                next_run_at = CASE WHEN :status = 'DEAD' THEN next_run_at
                                   ELSE now() + make_interval(secs => :delaySeconds) END,
                finished_at = CASE WHEN :status = 'DEAD' THEN now() END,
                last_error = :error,
                worker_id = NULL,
                lease_expires_at = NULL,
                deadline_at = NULL,
                updated_at = now()
            WHERE id = :id
            """;

    /** The duration stays empty, because nobody knows how long the handler really worked. */
    private static final String CLOSE_EXECUTION = """
            UPDATE job_executions
            SET status = :status,
                finished_at = now(),
                error = :error
            WHERE job_id = :id
              AND attempt = :attempt
            """;

    private static final String INSERT_DEAD_LETTER = """
            INSERT INTO dead_letters (id, job_id, dispatch_id, attempt, reason, detail)
            SELECT uuidv7(), id, dispatch_id, attempt, :reason, last_error
            FROM jobs
            WHERE id = :id
            """;

    /** @param attemptStatus LOST if the worker disappeared, TIMED_OUT if it is alive but could not end the attempt */
    record Recovered(UUID workerId, int attempt, ExecutionStatus attemptStatus, JobStatus jobStatus) {
    }

    private record Row(UUID workerId, int attempt, int attemptLimit, boolean leaseExpired, int maxAttempts,
            long backoffInitialMs, BigDecimal backoffMultiplier, long backoffMaxMs) {
    }

    private final JdbcClient jdbc;

    AbandonedJobs(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<UUID> find() {
        return jdbc.sql(FIND).query(UUID.class).list();
    }

    /**
     * Takes the job away from its worker. The lost attempt counts, so a job that crashes its workers cannot do so
     * forever.
     *
     * @return empty if another instance is recovering the job, or it no longer needs it
     */
    @Transactional
    Optional<Recovered> recover(UUID id) {
        Optional<Row> locked = jdbc.sql(LOCK).param("id", id).query(Row.class).optional();
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        Row job = locked.get();
        JobStatus next = job.attempt() < job.attemptLimit() ? JobStatus.RETRY_WAIT : JobStatus.DEAD;
        ExecutionStatus attemptStatus = job.leaseExpired() ? ExecutionStatus.LOST : ExecutionStatus.TIMED_OUT;
        String error = job.leaseExpired()
                ? "The worker stopped responding"
                : "The job did not end when its time was up";
        RetryPolicy policy = new RetryPolicy(job.maxAttempts(), job.backoffInitialMs(), job.backoffMultiplier(),
                job.backoffMaxMs());
        jdbc.sql(RELEASE)
                .param("status", next.name())
                .param("delaySeconds", Backoff.afterAttempt(job.attempt(), policy).toMillis() / 1000.0)
                .param("error", error)
                .param("id", id)
                .update();
        jdbc.sql(CLOSE_EXECUTION)
                .param("status", attemptStatus.name())
                .param("error", error)
                .param("id", id)
                .param("attempt", job.attempt())
                .update();
        if (next == JobStatus.DEAD) {
            jdbc.sql(INSERT_DEAD_LETTER)
                    .param("reason", DeadLetterReason.ATTEMPTS_EXHAUSTED.name())
                    .param("id", id)
                    .update();
        }
        return Optional.of(new Recovered(job.workerId(), job.attempt(), attemptStatus, next));
    }
}
