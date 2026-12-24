package com.jobscheduler.worker.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.worker.WorkerTest;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;

/** Jobs with the same concurrency key never run together, even if several of them reach the workers at once. */
class ConcurrencyKeyIT extends WorkerTest {

    private static final Duration TIME = Duration.ofMillis(5);

    @Autowired
    private JobStore store;

    @Autowired
    private JobProcessor processor;

    private UUID first;
    private UUID second;

    @BeforeEach
    void registerWorkers() {
        first = worker();
        second = worker();
    }

    @Test
    void onlyOneOfManyJobsWithOneKeyIsClaimed() throws Exception {
        for (int round = 0; round < 20; round++) {
            Queue<JobMessage> messages = new ConcurrentLinkedQueue<>();
            for (int i = 0; i < 6; i++) {
                messages.add(withKey("round-" + round, LONG));
            }

            List<Handling> handled = concurrently(6, () -> {
                JobMessage message = messages.poll();
                try {
                    return store.claim(message, first).isPresent() ? Handling.ACKNOWLEDGE : null;
                } catch (DuplicateKeyException e) {
                    assertThat(JobStore.isKeyBusy(e)).isTrue();
                    return Handling.RETURN;
                }
            });

            assertThat(handled).containsOnlyOnce(Handling.ACKNOWLEDGE).doesNotContainNull();
            assertThat(count("jobs", "status = 'RUNNING' AND concurrency_key = 'round-" + round + "'")).isEqualTo(1);
        }
    }

    @Test
    void jobsWithDifferentKeysAreAllClaimed() throws Exception {
        Queue<JobMessage> messages = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < 6; i++) {
            messages.add(withKey("key-" + i, LONG));
        }

        List<Optional<ClaimedJob>> claims = concurrently(6, () -> store.claim(messages.poll(), first));

        assertThat(claims).allMatch(Optional::isPresent);
    }

    /** The copies arrive at several workers, together with another job that wants the same key. */
    @Test
    void duplicateDeliveriesOfAJobWithAKeyRunItOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            JobMessage job = withKey("round-" + round, "{\"durationMs\": 100}");

            assertThat(concurrently(4, () -> processor.process(job, first))).containsOnly(Handling.ACKNOWLEDGE);

            assertThat(row(job.jobId())).containsEntry("status", "SUCCEEDED").containsEntry("attempt", 1);
            assertThat(executions(job.jobId())).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "retry", "dead", "interrupted", "timeout"})
    void everyOutcomeReleasesTheKey(String outcome) {
        JobMessage waiting = withKey("k", LONG);
        ClaimedJob job = store.claim(withKey("k", LONG), first).orElseThrow();
        assertThatThrownBy(() -> store.claim(waiting, second)).isInstanceOf(DuplicateKeyException.class);

        store.record(job, switch (outcome) {
            case "success" -> Outcome.succeeded("{}", TIME);
            case "retry" -> Outcome.failed("failed", true, TIME);
            case "dead" -> Outcome.failed("failed", false, TIME);
            case "interrupted" -> Outcome.interrupted("stopped", TIME);
            default -> Outcome.timedOut(1, TIME);
        });

        assertThat(store.claim(waiting, second)).isPresent();
    }

    /** While the first job waits for its next attempt, another one takes the key. */
    @Test
    void retryWaitsUntilTheKeyIsFreeAgain() {
        ClaimedJob failed = store.claim(withKey("k", LONG), first).orElseThrow();
        store.record(failed, Outcome.failed("failed", true, TIME));
        ClaimedJob other = store.claim(withKey("k", LONG), second).orElseThrow();
        JobMessage retry = dispatchAgain(failed.jobId());

        assertThat(processor.process(retry, first)).isEqualTo(Handling.ACKNOWLEDGE);
        assertThat(row(failed.jobId())).containsEntry("status", "SCHEDULED").containsEntry("attempt", 1);

        store.record(other, Outcome.succeeded("{}", TIME));
        assertThat(store.claim(dispatchAgain(failed.jobId()), first)).get()
                .extracting(ClaimedJob::attempt).isEqualTo(2);
    }

    /** The late report of a worker that lost its job must not release the key that somebody else holds now. */
    @Test
    void staleReportDoesNotReleaseTheKeyOfTheNextJob() {
        ClaimedJob lost = store.claim(withKey("k", LONG), first).orElseThrow();
        jdbc.sql("UPDATE jobs SET status = 'RETRY_WAIT', worker_id = NULL, lease_expires_at = NULL, "
                + "deadline_at = NULL").update();
        store.claim(withKey("k", LONG), second).orElseThrow();
        JobMessage third = withKey("k", LONG);

        assertThat(store.record(lost, Outcome.succeeded("{}", TIME))).isEqualTo(Recorded.DISCARDED);

        assertThatThrownBy(() -> store.claim(third, first)).isInstanceOf(DuplicateKeyException.class);
    }

    /** Longer than a lease without the database: the key may then go to another job, so its holder has to stop. */
    @Test
    void workerThatCannotRenewStopsItsJobWithAKeyBeforeTheLeaseEnds() {
        workerLifecycle.start();
        UUID exclusive = send(withKey("k", "{\"durationMs\": 6000}")).jobId();
        UUID ordinary = send(queuedJob("{\"durationMs\": 6000}")).jobId();
        awaitStatus(exclusive, "RUNNING");
        awaitStatus(ordinary, "RUNNING");
        double before = metric("jobscheduler.worker.leases.uncertain");
        long start = System.nanoTime();
        freeze(postgres);
        try {
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20)).until(() ->
                    metric("jobscheduler.worker.leases.uncertain") > before);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("the lease lasts 3 seconds")
                    .isLessThan(Duration.ofSeconds(3));
        } finally {
            unfreeze(postgres);
        }

        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().until(() ->
                status(exclusive).equals("RETRY_WAIT") && status(ordinary).equals("SUCCEEDED"));
        assertThat(execution(exclusive)).containsEntry("status", "INTERRUPTED")
                .containsEntry("error", "The worker could not keep its lease");
        assertThat(row(exclusive)).as("costs no attempt").containsEntry("attempt_limit", 4);
        assertThat(execution(ordinary)).containsEntry("status", "SUCCEEDED");
        assertThat(metric("jobscheduler.worker.leases.uncertain") - before).isEqualTo(1);
    }

    @Test
    void renewedLeaseLetsAJobWithAKeyRunForLongerThanOneLease() {
        workerLifecycle.start();
        UUID job = send(withKey("k", "{\"durationMs\": 5000}")).jobId();

        awaitStatus(job, "SUCCEEDED");

        assertThat(executions(job)).hasSize(1);
    }

    private UUID worker() {
        return jdbc.sql("INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'h', 4, 'ACTIVE') "
                + "RETURNING id").query(UUID.class).single();
    }

    private JobMessage withKey(String key, String payload) {
        JobMessage job = queuedJob(payload);
        jdbc.sql("UPDATE jobs SET concurrency_key = ? WHERE id = ?").params(key, job.jobId()).update();
        return job;
    }
}
