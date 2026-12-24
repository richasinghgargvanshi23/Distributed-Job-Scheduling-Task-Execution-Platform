package com.jobscheduler.controlplane.recovery;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.domain.ExecutionStatus;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.controlplane.coordination.Housekeeping;
import com.jobscheduler.controlplane.coordination.TurnLostException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * Marks workers without a heartbeat as DEAD and gives their jobs to others. The two are independent: a job is taken
 * away only when its own lease or deadline has passed. One instance at a time does this.
 */
@Component
class WorkerFailureRecovery {

    private static final Logger log = LoggerFactory.getLogger(WorkerFailureRecovery.class);

    private static final String MARK_DEAD = """
            WITH silent AS MATERIALIZED (
                SELECT id
                FROM workers
                WHERE status IN ('ACTIVE', 'DRAINING')
                  AND last_heartbeat_at < now() - make_interval(secs => :timeoutSeconds)
                FOR UPDATE SKIP LOCKED
            )
            UPDATE workers w
            SET status = 'DEAD'
            FROM silent
            WHERE w.id = silent.id
            RETURNING w.id
            """;

    private static final String TASK = "worker-failures";

    private final Housekeeping housekeeping;
    private final AbandonedJobs jobs;
    private final JdbcClient jdbc;
    private final RecoveryProperties properties;
    private final MeterRegistry metrics;
    private final Counter diedWorkers;
    private long graceStart = System.nanoTime();

    WorkerFailureRecovery(Housekeeping housekeeping, AbandonedJobs jobs, JdbcClient jdbc,
            RecoveryProperties properties, MeterRegistry metrics) {
        this.housekeeping = housekeeping;
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.properties = properties;
        this.metrics = metrics;
        this.diedWorkers = metrics.counter("jobscheduler.workers.died");
        recoveredJobs(ExecutionStatus.LOST);
        recoveredJobs(ExecutionStatus.TIMED_OUT);
    }

    private Counter recoveredJobs(ExecutionStatus attempt) {
        return metrics.counter("jobscheduler.jobs.recovered", "attempt", attempt.name().toLowerCase(Locale.ROOT));
    }

    @Scheduled(fixedDelayString = "${jobscheduler.recovery.poll-interval}")
    void recover() {
        try {
            // Every instance does this in every pass, so that each one notices a failure of the database.
            List<UUID> abandoned = jobs.find();
            if (System.nanoTime() - graceStart < properties.graceAfterOutage().toNanos()) {
                return;
            }
            housekeeping.run(TASK, turn -> {
                markDeadWorkers(turn);
                abandoned.forEach(id -> recover(turn, id));
            });
        } catch (RuntimeException e) {
            // Healthy workers could not renew their leases either.
            graceStart = System.nanoTime();
            log.warn("Could not check for failed workers. Nothing is taken from workers for the next {}: {}",
                    properties.graceAfterOutage(), e.getMessage());
        }
    }

    private void markDeadWorkers(Housekeeping.Turn turn) {
        List<UUID> dead = turn.change(() -> jdbc.sql(MARK_DEAD)
                .param("timeoutSeconds", properties.workerTimeout().toSeconds())
                .query(UUID.class).list());
        if (!dead.isEmpty()) {
            diedWorkers.increment(dead.size());
            log.warn("Marked workers as DEAD, because their heartbeat stopped: {}", dead);
        }
    }

    private void recover(Housekeeping.Turn turn, UUID id) {
        try {
            turn.change(() -> jobs.recover(id)).ifPresent(recovered -> report(id, recovered));
        } catch (TurnLostException | DataAccessResourceFailureException | TransactionException e) {
            // Another instance has taken over or the database is unreachable, so the remaining jobs are left alone.
            throw e;
        } catch (RuntimeException e) {
            // One defective job must not hold up the others.
            log.error("Job {} could not be recovered", id, e);
        }
    }

    private void report(UUID id, AbandonedJobs.Recovered recovered) {
        recoveredJobs(recovered.attemptStatus()).increment();
        if (recovered.jobStatus() == JobStatus.DEAD) {
            metrics.counter("jobscheduler.dead.letters",
                    "reason", DeadLetterReason.ATTEMPTS_EXHAUSTED.name().toLowerCase(Locale.ROOT)).increment();
        }
        log.warn("Took job {} attempt {} away from worker {}: the attempt is {}, the job is {}", id,
                recovered.attempt(), recovered.workerId(), recovered.attemptStatus(), recovered.jobStatus());
    }
}
