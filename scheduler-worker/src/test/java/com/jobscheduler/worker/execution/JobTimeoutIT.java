package com.jobscheduler.worker.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.worker.WorkerTest;
import com.jobscheduler.worker.handler.LoopbackHttpConfiguration;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

/** Every job type is ended when its time is up, and the attempt counts like a failed one. */
@Import(LoopbackHttpConfiguration.class)
class JobTimeoutIT extends WorkerTest {

    @Autowired
    private JobProcessor processor;

    @Autowired
    private JobStore store;

    @Autowired
    private TransactionTemplate transaction;

    private UUID workerId;

    @BeforeEach
    void createWorker() {
        workerId = jdbc.sql("""
                INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'host', 4, 'ACTIVE')
                RETURNING id""").query(UUID.class).single();
    }

    @Test
    void simulatedJobTimesOutAndIsRepeatedLater() {
        JobMessage job = withOneSecond(queuedJob(LONG));

        assertThat(processor.process(job, workerId)).isEqualTo(Handling.ACKNOWLEDGE);

        assertTimedOut(job.jobId(), 1);
        assertThat(count("jobs", "next_run_at > updated_at + interval '700 milliseconds'"))
                .as("waits for the backoff").isEqualTo(1);
        assertThat(count("dead_letters", "true")).isZero();
    }

    @Test
    void httpRequestTimesOut() throws Exception {
        // Accepts connections but never answers.
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            JobMessage job = withOneSecond(queuedJob("HTTP_REQUEST",
                    "{\"url\": \"http://example.com:" + server.getLocalPort() + "/\", \"method\": \"GET\"}"));

            processor.process(job, workerId);

            assertTimedOut(job.jobId(), 1);
        }
    }

    /** A locked table keeps the query waiting, which does not react to an interrupt. */
    @Test
    void reportGenerationTimesOut() throws Exception {
        JobMessage message = withOneSecond(queuedJob("REPORT_GENERATION",
                "{\"from\": \"2026-01-01T00:00:00Z\", \"to\": \"2026-12-31T00:00:00Z\"}"));
        ClaimedJob job = store.claim(message, workerId).orElseThrow();
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> lock = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            jdbc.sql("LOCK TABLE jobs IN ACCESS EXCLUSIVE MODE").update();
            locked.countDown();
            await().pollDelay(Duration.ofMillis(2900)).until(() -> true);
        }));
        locked.await();

        processor.execute(job, System.nanoTime());
        lock.join();

        assertTimedOut(message.jobId(), 1);
        assertThat((Long) execution(message.jobId()).get("duration_ms"))
                .as("the query was cancelled before the lock was released").isBetween(1000L, 2800L);
    }

    /** The largest job allowed takes less than a second, the shortest timeout, so this one has no time at all. */
    @Test
    void dataProcessingTimesOut() {
        JobMessage message = queuedJob("DATA_PROCESSING", "{\"records\": 1000000, \"seed\": 1}");
        ClaimedJob job = store.claim(message, workerId).orElseThrow();

        processor.execute(new ClaimedJob(job.jobId(), job.workerId(), job.attempt(), job.ownerId(), job.type(),
                job.payload(), 0, job.maxAttempts(), job.backoffInitialMs(), job.backoffMultiplier(),
                job.backoffMaxMs(), false, 0), System.nanoTime());

        assertThat(row(message.jobId())).containsEntry("status", "RETRY_WAIT");
        assertThat(execution(message.jobId())).containsEntry("status", "TIMED_OUT").containsEntry("result", null);
    }

    @Test
    void lastAttemptThatTimesOutEndsTheJob() {
        JobMessage job = withOneSecond(queuedJob(LONG));
        jdbc.sql("UPDATE jobs SET attempt = 2").update();

        assertThat(processor.process(job, workerId)).isEqualTo(Handling.REJECT);

        assertThat(row(job.jobId())).containsEntry("status", "DEAD").containsEntry("attempt", 3);
        assertThat(execution(job.jobId())).containsEntry("status", "TIMED_OUT");
        assertThat(count("dead_letters", "reason = 'ATTEMPTS_EXHAUSTED' AND attempt = 3")).isEqualTo(1);
    }

    @Test
    void resultThatComesTooLateDoesNotCount() {
        JobMessage job = withOneSecond(queuedJob("{\"durationMs\": 1500, \"ignoreInterrupt\": true}"));

        processor.process(job, workerId);

        assertTimedOut(job.jobId(), 1);
        assertThat(row(job.jobId())).containsEntry("result", null);
    }

    @Test
    void jobThatEndsInTimeIsNotDisturbedAndNeitherIsTheNextOne() {
        for (int i = 0; i < 2; i++) {
            JobMessage job = withOneSecond(queuedJob("{\"durationMs\": 700}"));
            processor.process(job, workerId);
            assertThat(row(job.jobId())).containsEntry("status", "SUCCEEDED");
        }
    }

    /** The control plane gives the job to another worker, while the first one is still occupied by it. */
    @Test
    void workerWhoseJobWasRecoveredCannotOverwriteTheNewerAttempt() {
        JobMessage job = withOneSecond(queuedJob("{\"durationMs\": 3000, \"ignoreInterrupt\": true}"));
        CompletableFuture<Handling> stuck = CompletableFuture.supplyAsync(() -> processor.process(job, workerId));
        awaitStatus(job.jobId(), "RUNNING");
        jdbc.sql("UPDATE job_executions SET status = 'LOST', finished_at = now()").update();
        JobMessage again = dispatchAgain(job.jobId());
        jdbc.sql("UPDATE jobs SET payload = '{\"durationMs\": 0}'").update();
        assertThat(processor.process(again, workerId)).isEqualTo(Handling.ACKNOWLEDGE);

        assertThat(stuck.join()).isEqualTo(Handling.ACKNOWLEDGE);

        assertThat(row(job.jobId())).containsEntry("status", "SUCCEEDED").containsEntry("attempt", 2)
                .containsEntry("last_error", null);
        assertThat(executions(job.jobId())).extracting(execution -> execution.get("status"))
                .containsExactly("LOST", "SUCCEEDED");
    }

    private JobMessage withOneSecond(JobMessage job) {
        jdbc.sql("UPDATE jobs SET timeout_seconds = 1 WHERE id = ?").param(job.jobId()).update();
        return job;
    }

    private void assertTimedOut(UUID job, int attempt) {
        String error = "The job did not finish within 1 seconds";
        assertThat(row(job)).containsEntry("status", "RETRY_WAIT").containsEntry("attempt", attempt)
                .containsEntry("attempt_limit", 3).containsEntry("last_error", error);
        assertThat(execution(job)).containsEntry("status", "TIMED_OUT").containsEntry("error", error);
        assertThat((Long) execution(job).get("duration_ms")).isBetween(1000L, 2900L);
    }
}
