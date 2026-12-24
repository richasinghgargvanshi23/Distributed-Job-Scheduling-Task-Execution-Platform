package com.jobscheduler.worker.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.jobscheduler.common.domain.Worker;
import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.repository.WorkerRepository;
import com.jobscheduler.worker.WorkerTest;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

/** The conditional updates that keep a job with one owner. No worker is running here. */
class JobStoreIT extends WorkerTest {

    private static final Duration TIME = Duration.ofMillis(1234);

    @Autowired
    private JobStore store;

    @Autowired
    private WorkerRepository workers;

    private UUID first;
    private UUID second;

    @BeforeEach
    void registerWorkers() {
        first = workers.save(new Worker("first", 1)).getId();
        second = workers.save(new Worker("second", 1)).getId();
    }

    @Test
    void claimStartsAnAttemptWithLeaseAndDeadline() {
        JobMessage message = queuedJob(LONG);

        ClaimedJob job = store.claim(message, first).orElseThrow();

        assertThat(job.jobId()).isEqualTo(message.jobId());
        assertThat(job.workerId()).isEqualTo(first);
        assertThat(job.ownerId()).isEqualTo(ownerId);
        assertThat(job.attempt()).isEqualTo(1);
        assertThat(job.payload()).isEqualTo(LONG);
        assertThat(row(job.jobId())).containsEntry("status", "RUNNING").containsEntry("worker_id", first)
                .containsEntry("attempt", 1);
        assertThat(seconds(job, "lease_expires_at")).isEqualTo(3);
        assertThat(seconds(job, "deadline_at")).as("timeout of 300 plus 60").isEqualTo(360);
        assertThat(execution(job.jobId())).containsEntry("status", "RUNNING").containsEntry("attempt", 1)
                .containsEntry("worker_id", first).containsEntry("finished_at", null);
    }

    @Test
    void onlyOneOfManyWorkersClaimsAJob() throws Exception {
        for (int round = 0; round < 20; round++) {
            JobMessage message = queuedJob(LONG);

            List<Optional<ClaimedJob>> claims = concurrently(8, () -> store.claim(message, first));

            assertThat(claims.stream().filter(Optional::isPresent)).hasSize(1);
            assertThat(row(message.jobId())).containsEntry("attempt", 1);
            assertThat(executions(message.jobId())).hasSize(1);
        }
    }

    @Test
    void claimAndCancellationExcludeEachOther() throws Exception {
        for (int round = 0; round < 20; round++) {
            JobMessage message = queuedJob(LONG);
            Queue<Boolean> turns = new ConcurrentLinkedQueue<>(List.of(true, false));

            List<Boolean> won = concurrently(2, () -> Objects.requireNonNull(turns.poll())
                    ? store.claim(message, first).isPresent()
                    : jdbc.sql("UPDATE jobs SET status = 'CANCELLED' WHERE id = ? AND status = 'QUEUED'")
                            .param(message.jobId()).update() == 1);

            assertThat(won).containsExactlyInAnyOrder(true, false);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "status = 'CANCELLED'",
        "status = 'CANCELLED', deleted_at = now(), deleted_by = owner_id",
        "status = 'SCHEDULED'",
        "status = 'RETRY_WAIT'",
        "status = 'SUCCEEDED'",
        "status = 'DEAD'",
        "dispatch_id = uuidv7()"})
    void jobsThatHaveMovedOnCannotBeClaimed(String change) {
        JobMessage message = queuedJob(LONG);
        set(message.jobId(), change);
        String before = status(message.jobId());

        assertThat(store.claim(message, first)).isEmpty();

        assertThat(status(message.jobId())).isEqualTo(before);
        assertThat(executions(message.jobId())).isEmpty();
    }

    @Test
    void claimWithoutAnExecutionIsRolledBack() {
        JobMessage message = queuedJob(LONG);
        jdbc.sql("ALTER TABLE job_executions ADD CONSTRAINT injected CHECK (attempt > 1)").update();
        try {
            assertThatThrownBy(() -> store.claim(message, first)).isInstanceOf(DataAccessException.class);
        } finally {
            jdbc.sql("ALTER TABLE job_executions DROP CONSTRAINT injected").update();
        }
        assertThat(row(message.jobId())).containsEntry("status", "QUEUED").containsEntry("attempt", 0);
        assertThat(store.claim(message, first)).isPresent();
    }

    @Test
    void jobWithABusyKeyWaitsWithoutLosingAnAttempt() {
        JobMessage running = queuedJob(LONG);
        JobMessage waiting = queuedJob(LONG);
        set(running.jobId(), "concurrency_key = 'k'");
        set(waiting.jobId(), "concurrency_key = 'k'");
        store.claim(running, first);

        assertThatThrownBy(() -> store.claim(waiting, second))
                .isInstanceOfSatisfying(DuplicateKeyException.class, e -> assertThat(JobStore.isKeyBusy(e)).isTrue());
        store.postpone(waiting);

        assertThat(row(waiting.jobId())).containsEntry("status", "SCHEDULED").containsEntry("attempt", 0)
                .containsEntry("dispatch_id", null);
        assertThat(seconds(waiting.jobId(), "next_run_at")).isEqualTo(5);
        assertThat(executions(waiting.jobId())).isEmpty();
    }

    @Test
    void renewalExtendsOnlyJobsThatTheWorkerStillOwns() {
        ClaimedJob owned = claimed(first);
        ClaimedJob repeated = claimed(first);
        ClaimedJob taken = claimed(first);
        ClaimedJob finished = claimed(first);
        // The same worker owns a later attempt of this job.
        store.claim(dispatchAgain(repeated.jobId()), first);
        store.claim(dispatchAgain(taken.jobId()), second);
        store.record(finished, Outcome.succeeded("{}", TIME));
        jdbc.sql("UPDATE jobs SET lease_expires_at = now() - interval '1 second' WHERE status = 'RUNNING'").update();

        Set<UUID> renewed = store.renew(first, List.of(owned, repeated, taken, finished));

        assertThat(renewed).containsExactly(owned.jobId());
        assertThat(count("jobs", "lease_expires_at > now()")).isEqualTo(1);
    }

    @Test
    void successIsRecordedOnJobAndExecution() {
        ClaimedJob job = claimed(first);
        set(job.jobId(), "last_error = 'earlier'");

        assertThat(store.record(job, Outcome.succeeded("{\"a\": 1}", TIME))).isEqualTo(Recorded.FINISHED);

        assertThat(row(job.jobId())).containsEntry("status", "SUCCEEDED").containsEntry("last_error", null)
                .containsEntry("worker_id", null).containsEntry("lease_expires_at", null);
        assertThat(row(job.jobId()).get("finished_at")).isNotNull();
        assertThat(row(job.jobId()).get("result")).hasToString("{\"a\": 1}");
        assertThat(execution(job.jobId())).containsEntry("status", "SUCCEEDED").containsEntry("duration_ms", 1234L);
        assertThat(execution(job.jobId()).get("result")).hasToString("{\"a\": 1}");
    }

    @Test
    void failureIsRepeatedAfterADelayThatGrowsUntilTheLimit() {
        ClaimedJob job = claimed(first);
        assertThat(store.record(job, Outcome.failed("boom", true, TIME))).isEqualTo(Recorded.FINISHED);
        assertThat(row(job.jobId())).containsEntry("status", "RETRY_WAIT").containsEntry("last_error", "boom")
                .containsEntry("finished_at", null);
        assertThat(milliseconds(job.jobId())).isBetween(800L, 1200L);

        job = store.claim(dispatchAgain(job.jobId()), second).orElseThrow();
        store.record(job, Outcome.failed("boom", true, TIME));
        assertThat(milliseconds(job.jobId())).isBetween(1600L, 2400L);

        job = store.claim(dispatchAgain(job.jobId()), first).orElseThrow();
        assertThat(store.record(job, Outcome.failed("last", true, TIME))).isEqualTo(Recorded.DEAD);
        assertThat(row(job.jobId())).containsEntry("status", "DEAD").containsEntry("attempt", 3);
        assertThat(row(job.jobId()).get("finished_at")).isNotNull();
        assertThat(executions(job.jobId())).extracting(execution -> execution.get("attempt"),
                execution -> execution.get("status"), execution -> execution.get("worker_id")).containsExactly(
                tuple(1, "FAILED", first),
                tuple(2, "FAILED", second),
                tuple(3, "FAILED", first));
        assertThat(deadLetters()).containsExactly("ATTEMPTS_EXHAUSTED 3 last");
    }

    @Test
    void permanentFailureEndsTheJobAtOnce() {
        ClaimedJob job = claimed(first);

        assertThat(store.record(job, Outcome.failed("no", false, TIME))).isEqualTo(Recorded.DEAD);

        assertThat(status(job.jobId())).isEqualTo("DEAD");
        assertThat(deadLetters()).containsExactly("NON_RETRYABLE 1 no");
    }

    @Test
    void failureWithoutItsDeadLetterIsRolledBack() {
        ClaimedJob job = claimed(first);
        jdbc.sql("ALTER TABLE dead_letters ADD CONSTRAINT injected CHECK (attempt > 1)").update();
        try {
            assertThatThrownBy(() -> store.record(job, Outcome.failed("no", false, TIME)))
                    .isInstanceOf(DataAccessException.class);
        } finally {
            jdbc.sql("ALTER TABLE dead_letters DROP CONSTRAINT injected").update();
        }
        assertThat(status(job.jobId())).isEqualTo("RUNNING");
        assertThat(execution(job.jobId())).containsEntry("status", "RUNNING");
    }

    @Test
    void interruptedJobReturnsAtOnceAndKeepsItsAttempts() {
        JobMessage message = queuedJob(LONG);
        set(message.jobId(), "attempt_limit = 1, max_attempts = 1");
        ClaimedJob job = store.claim(message, first).orElseThrow();

        assertThat(store.record(job, Outcome.interrupted("stopped", TIME))).isEqualTo(Recorded.FINISHED);

        assertThat(row(job.jobId())).containsEntry("status", "RETRY_WAIT").containsEntry("attempt", 1)
                .containsEntry("attempt_limit", 2);
        assertThat(seconds(job.jobId(), "next_run_at")).isZero();
        assertThat(execution(job.jobId())).containsEntry("status", "INTERRUPTED");
    }

    @Test
    void lateReportsDoNotTouchANewerAttempt() {
        ClaimedJob old = claimed(first);
        ClaimedJob current = store.claim(dispatchAgain(old.jobId()), second).orElseThrow();
        // The right attempt, but reported by the wrong worker.
        ClaimedJob foreign = new ClaimedJob(current.jobId(), first, 2, ownerId, "SIMULATED", "{}", 1, 3, 0,
                current.backoffMultiplier(), 0, false, 0);

        for (ClaimedJob stale : List.of(old, foreign)) {
            for (Outcome outcome : List.of(Outcome.succeeded("{\"stale\": true}", TIME),
                    Outcome.failed("stale", true, TIME), Outcome.failed("stale", false, TIME),
                    Outcome.interrupted("stopped", TIME))) {
                assertThat(store.record(stale, outcome)).isEqualTo(Recorded.DISCARDED);
            }
        }
        assertThat(row(old.jobId())).containsEntry("status", "RUNNING").containsEntry("worker_id", second)
                .containsEntry("attempt", 2).containsEntry("result", null).containsEntry("last_error", null);
        assertThat(executions(old.jobId())).extracting(execution -> execution.get("status")).containsOnly("RUNNING");

        store.record(current, Outcome.succeeded("{\"stale\": false}", TIME));
        assertThat(store.record(old, Outcome.failed("stale", false, TIME))).isEqualTo(Recorded.DISCARDED);
        assertThat(row(old.jobId()).get("result")).hasToString("{\"stale\": false}");
        assertThat(deadLetters()).isEmpty();
    }

    /** Here the worker's ID matches, so only the attempt tells the two apart. */
    @Test
    void lateReportDoesNotTouchANewerAttemptOfTheSameWorker() {
        ClaimedJob old = claimed(first);
        ClaimedJob current = store.claim(dispatchAgain(old.jobId()), first).orElseThrow();

        assertThat(store.record(old, Outcome.succeeded("{}", TIME))).isEqualTo(Recorded.DISCARDED);
        assertThat(store.record(old, Outcome.failed("stale", false, TIME))).isEqualTo(Recorded.DISCARDED);
        assertThat(store.record(old, Outcome.interrupted("stopped", TIME))).isEqualTo(Recorded.DISCARDED);

        assertThat(row(old.jobId())).containsEntry("status", "RUNNING").containsEntry("attempt", 2);
        assertThat(store.record(current, Outcome.succeeded("{}", TIME))).isEqualTo(Recorded.FINISHED);
    }

    @Test
    void repeatingARecordedOutcomeChangesNothing() {
        ClaimedJob succeeded = claimed(first);
        store.record(succeeded, Outcome.succeeded("{}", TIME));
        ClaimedJob failed = claimed(first);
        store.record(failed, Outcome.failed("no", false, TIME));

        assertThat(store.record(succeeded, Outcome.succeeded("{}", TIME))).isEqualTo(Recorded.FINISHED);
        assertThat(store.record(failed, Outcome.failed("no", false, TIME))).isEqualTo(Recorded.FINISHED);

        assertThat(deadLetters()).hasSize(1);
        assertThat(status(succeeded.jobId())).isEqualTo("SUCCEEDED");
    }

    private ClaimedJob claimed(UUID workerId) {
        return store.claim(queuedJob(LONG), workerId).orElseThrow();
    }

    private long seconds(ClaimedJob job, String column) {
        return seconds(job.jobId(), column);
    }

    /** Between the last change of the job and the given time. */
    private long seconds(UUID jobId, String column) {
        return difference(jobId, column).toSeconds();
    }

    private long milliseconds(UUID jobId) {
        return difference(jobId, "next_run_at").toMillis();
    }

    private Duration difference(UUID jobId, String column) {
        return Duration.between(((Timestamp) row(jobId).get("updated_at")).toInstant(),
                ((Timestamp) row(jobId).get(column)).toInstant());
    }

    private List<String> deadLetters() {
        return jdbc.sql("""
                SELECT concat_ws(' ', reason, attempt, detail) FROM dead_letters WHERE dispatch_id IS NOT NULL""")
                .query(String.class).list();
    }
}
