package com.jobscheduler.worker.execution;

import com.jobscheduler.common.domain.ExecutionStatus;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.retry.Backoff;
import com.jobscheduler.worker.config.WorkerProperties;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every change that a worker makes to a job. Each one is a conditional update that matches nothing if the job has
 * moved on, so a stale message or a stale worker cannot change it.
 */
@Repository
public class JobStore {

    /** Time beyond the job's timeout after which even a renewed lease no longer protects the attempt. */
    private static final Duration DEADLINE_GRACE = Duration.ofSeconds(60);

    private static final Duration BUSY_KEY_DELAY = Duration.ofSeconds(5);

    private static final String CLAIM = """
            UPDATE jobs
            SET status = 'RUNNING',
                worker_id = :workerId,
                attempt = attempt + 1,
                started_at = now(),
                lease_expires_at = now() + make_interval(secs => :leaseSeconds),
                deadline_at = now() + make_interval(secs => timeout_seconds + :graceSeconds),
                updated_at = now()
            WHERE id = :jobId
              AND status = 'QUEUED'
              AND dispatch_id = :dispatchId
            RETURNING id AS job_id, worker_id, attempt, owner_id, type, payload::text AS payload, timeout_seconds,
                      max_attempts, backoff_initial_ms, backoff_multiplier, backoff_max_ms,
                      concurrency_key IS NOT NULL AS exclusive,
                      extract(epoch FROM now() - next_run_at) AS waited_seconds
            """;

    private static final String START_EXECUTION = """
            INSERT INTO job_executions (id, job_id, attempt, worker_id, status)
            VALUES (uuidv7(), :jobId, :attempt, :workerId, 'RUNNING')
            """;

    private static final String POSTPONE = """
            UPDATE jobs
            SET status = 'SCHEDULED',
                next_run_at = now() + make_interval(secs => :delaySeconds),
                dispatch_id = NULL,
                queued_at = NULL,
                published_at = NULL,
                updated_at = now()
            WHERE id = :jobId
              AND status = 'QUEUED'
              AND dispatch_id = :dispatchId
            """;

    private static final String RENEW = """
            UPDATE jobs j
            SET lease_expires_at = now() + make_interval(secs => :leaseSeconds)
            FROM unnest(CAST(:jobIds AS uuid[]), CAST(:attempts AS integer[])) AS held (job_id, attempt)
            WHERE j.id = held.job_id
              AND j.attempt = held.attempt
              AND j.worker_id = :workerId
              AND j.status = 'RUNNING'
            RETURNING j.id
            """;

    private static final String OWNED = """
            WHERE id = :jobId
              AND status = 'RUNNING'
              AND worker_id = :workerId
              AND attempt = :attempt
            """;

    private static final String COMPLETE = """
            UPDATE jobs
            SET status = 'SUCCEEDED',
                result = CAST(:result AS jsonb),
                last_error = NULL,
                finished_at = now(),
                worker_id = NULL,
                lease_expires_at = NULL,
                deadline_at = NULL,
                updated_at = now()
            """ + OWNED;

    private static final String FAIL = """
            UPDATE jobs
            SET status = CASE WHEN :retryable AND attempt < attempt_limit THEN 'RETRY_WAIT' ELSE 'DEAD' END,
                next_run_at = CASE WHEN :retryable AND attempt < attempt_limit
                                   THEN now() + make_interval(secs => :delaySeconds) ELSE next_run_at END,
                finished_at = CASE WHEN :retryable AND attempt < attempt_limit THEN NULL ELSE now() END,
                last_error = :error,
                worker_id = NULL,
                lease_expires_at = NULL,
                deadline_at = NULL,
                updated_at = now()
            """ + OWNED + "RETURNING status";

    /** Raises the limit, because being interrupted by a shutdown must not cost the job one of its attempts. */
    private static final String GIVE_BACK = """
            UPDATE jobs
            SET status = 'RETRY_WAIT',
                attempt_limit = attempt_limit + 1,
                next_run_at = now(),
                last_error = :error,
                worker_id = NULL,
                lease_expires_at = NULL,
                deadline_at = NULL,
                updated_at = now()
            """ + OWNED;

    private static final String FINISH_EXECUTION = """
            UPDATE job_executions
            SET status = :status,
                finished_at = now(),
                duration_ms = :durationMs,
                result = CAST(:result AS jsonb),
                error = :error
            WHERE job_id = :jobId
              AND attempt = :attempt
            """;

    private static final String INSERT_DEAD_LETTER = """
            INSERT INTO dead_letters (id, job_id, dispatch_id, attempt, reason, detail)
            SELECT uuidv7(), id, dispatch_id, attempt, :reason, last_error
            FROM jobs
            WHERE id = :jobId
            """;

    private final JdbcClient jdbc;
    private final Duration leaseDuration;

    JobStore(JdbcClient jdbc, WorkerProperties properties) {
        this.jdbc = jdbc;
        this.leaseDuration = properties.leaseDuration();
    }

    /**
     * Takes the job if the message is still current, and records the start of the attempt.
     *
     * @return empty if the message is out of date, was delivered twice or belongs to a cancelled job
     * @throws DuplicateKeyException if a job with the same concurrency key is running; see {@link #isKeyBusy}
     */
    @Transactional
    public Optional<ClaimedJob> claim(JobMessage message, UUID workerId) {
        Optional<ClaimedJob> claimed = jdbc.sql(CLAIM)
                .param("workerId", workerId)
                .param("leaseSeconds", leaseDuration.toSeconds())
                .param("graceSeconds", DEADLINE_GRACE.toSeconds())
                .param("jobId", message.jobId())
                .param("dispatchId", message.dispatchId())
                .query(ClaimedJob.class).optional();
        claimed.ifPresent(job -> jdbc.sql(START_EXECUTION)
                .param("jobId", job.jobId())
                .param("attempt", job.attempt())
                .param("workerId", workerId)
                .update());
        return claimed;
    }

    static boolean isKeyBusy(DuplicateKeyException e) {
        return String.valueOf(e.getMessage()).contains("uq_jobs_running_concurrency_key");
    }

    /** Returns an unclaimed job to the schedule for a moment. This does not use up an attempt. */
    @Transactional
    public void postpone(JobMessage message) {
        jdbc.sql(POSTPONE)
                .param("delaySeconds", BUSY_KEY_DELAY.toSeconds())
                .param("jobId", message.jobId())
                .param("dispatchId", message.dispatchId())
                .update();
    }

    /** @return the jobs whose lease was renewed; the others no longer belong to this worker */
    @Transactional
    public Set<UUID> renew(UUID workerId, Collection<ClaimedJob> held) {
        return new HashSet<>(jdbc.sql(RENEW)
                .param("leaseSeconds", leaseDuration.toSeconds())
                .param("jobIds", held.stream().map(job -> job.jobId().toString()).toArray(String[]::new))
                .param("attempts", held.stream().map(ClaimedJob::attempt).toArray(Integer[]::new))
                .param("workerId", workerId)
                .query(UUID.class).list());
    }

    /**
     * Ends the attempt on the job, its execution and, if the job failed for good, the dead letters, all or nothing.
     * Safe to repeat when it is unclear whether an earlier call was committed.
     */
    @Transactional
    Recorded record(ClaimedJob job, Outcome outcome) {
        Optional<JobStatus> status = switch (outcome.status()) {
            case SUCCEEDED -> updateOwned(job, jdbc.sql(COMPLETE).param("result", outcome.result()),
                    JobStatus.SUCCEEDED);
            case INTERRUPTED -> updateOwned(job, jdbc.sql(GIVE_BACK).param("error", outcome.error()),
                    JobStatus.RETRY_WAIT);
            default -> fail(job, outcome);
        };
        if (status.isEmpty()) {
            return wasRecordedBefore(job, outcome.status()) ? Recorded.FINISHED : Recorded.DISCARDED;
        }
        jdbc.sql(FINISH_EXECUTION)
                .param("status", outcome.status().name())
                .param("durationMs", outcome.duration().toMillis())
                .param("result", outcome.result())
                .param("error", outcome.error())
                .param("jobId", job.jobId())
                .param("attempt", job.attempt())
                .update();
        if (status.get() != JobStatus.DEAD) {
            return Recorded.FINISHED;
        }
        jdbc.sql(INSERT_DEAD_LETTER).param("reason", outcome.deadLetterReason().name()).param("jobId", job.jobId()).update();
        return Recorded.DEAD;
    }

    private static Optional<JobStatus> updateOwned(ClaimedJob job, JdbcClient.StatementSpec update, JobStatus next) {
        return withOwner(job, update).update() == 1 ? Optional.of(next) : Optional.empty();
    }

    private Optional<JobStatus> fail(ClaimedJob job, Outcome outcome) {
        Duration delay = Backoff.afterAttempt(job.attempt(), job.retryPolicy());
        return withOwner(job, jdbc.sql(FAIL))
                .param("retryable", outcome.retryable())
                .param("delaySeconds", delay.toMillis() / 1000.0)
                .param("error", outcome.error())
                .query(JobStatus.class).optional();
    }

    private static JdbcClient.StatementSpec withOwner(ClaimedJob job, JdbcClient.StatementSpec statement) {
        return statement.param("jobId", job.jobId())
                .param("workerId", job.workerId())
                .param("attempt", job.attempt());
    }

    /** A connection can break after the commit and before its confirmation. */
    private boolean wasRecordedBefore(ClaimedJob job, ExecutionStatus status) {
        return jdbc.sql("SELECT status FROM job_executions WHERE job_id = ? AND attempt = ?")
                .params(job.jobId(), job.attempt())
                .query(ExecutionStatus.class).optional()
                .filter(status::equals).isPresent();
    }
}
