package com.jobscheduler.worker.registration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.worker.WorkerTest;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class WorkerLifecycleIT extends WorkerTest {

    @Autowired
    private WorkerLifecycle worker;

    @Test
    void registersWithANewIdentityAtEveryStart() throws Exception {
        worker.start();
        UUID first = worker.workerId();
        assertThat(workerRow(first)).containsEntry("status", "ACTIVE").containsEntry("capacity", CAPACITY)
                .containsEntry("hostname", InetAddress.getLocalHost().getHostName())
                .containsEntry("stopped_at", null);
        await().atMost(Duration.ofSeconds(15)).until(worker::isHealthy);
        worker.stop();
        assertThat(worker.isHealthy()).isFalse();
        assertThat(workerRow(first)).containsEntry("status", "STOPPED");
        assertThat(workerRow(first).get("stopped_at")).isNotNull();

        worker.start();

        assertThat(worker.workerId()).isNotEqualTo(first);
        assertThat(count("workers", "true")).isEqualTo(2);
        assertThat(workerRow(first)).containsEntry("status", "STOPPED");
    }

    @Test
    void heartbeatsWhileIdleAndReturnsFromTheDead() {
        worker.start();
        Object registered = workerRow(worker.workerId()).get("last_heartbeat_at");
        jdbc.sql("UPDATE workers SET status = 'DEAD'").update();

        await().atMost(Duration.ofSeconds(10)).until(() ->
                workerRow(worker.workerId()).get("status").equals("ACTIVE"));

        assertThat(workerRow(worker.workerId()).get("last_heartbeat_at")).isNotEqualTo(registered);
    }

    @Test
    void leaseIsRenewedForAsLongAsTheJobRuns() {
        worker.start();
        // Longer than the lease of 3 seconds.
        UUID job = send(queuedJob("{\"durationMs\": 5000}")).jobId();
        awaitStatus(job, "RUNNING");
        List<Object> leases = new ArrayList<>();
        List<Boolean> valid = new ArrayList<>();
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).until(() -> {
            Map<String, Object> row = jdbc.sql(
                    "SELECT status, lease_expires_at, lease_expires_at > now() AS valid FROM jobs").query().singleRow();
            if (row.get("lease_expires_at") != null) {
                leases.add(row.get("lease_expires_at"));
                valid.add((Boolean) row.get("valid"));
            }
            return row.get("status").equals("SUCCEEDED");
        });

        assertThat(leases.stream().distinct()).hasSizeGreaterThan(5);
        assertThat(valid).containsOnly(true);
        assertThat(executions(job)).hasSize(1);
    }

    @Test
    void workerIsUnhealthyOnlyWhileEverySlotIsStuck() {
        worker.start();
        List<UUID> jobs = new ArrayList<>();
        for (int i = 0; i < CAPACITY; i++) {
            JobMessage job = queuedJob("{\"durationMs\": 6000, \"ignoreInterrupt\": true}");
            // The first one still has time when the others are already stuck.
            jdbc.sql("UPDATE jobs SET timeout_seconds = ? WHERE id = ?").params(i == 0 ? 4 : 1, job.jobId())
                    .update();
            jobs.add(send(job).jobId());
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> stuckSlots() == CAPACITY - 1);
        assertThat(worker.isHealthy()).as("one slot is left").isTrue();

        await().atMost(Duration.ofSeconds(10)).until(() -> stuckSlots() == CAPACITY);
        assertThat(worker.isHealthy()).isFalse();
        assertThat(count("jobs", "status = 'RUNNING' AND lease_expires_at > now()")).as("leases go on")
                .isEqualTo(CAPACITY);

        await().atMost(Duration.ofSeconds(15)).until(() -> count("job_executions", "status = 'TIMED_OUT'") == CAPACITY);
        await().atMost(Duration.ofSeconds(5)).until(worker::isHealthy);
        assertThat(stuckSlots()).isZero();
        jobs.forEach(job -> assertThat(row(job)).containsEntry("status", "RETRY_WAIT"));
    }

    @Test
    void jobThatWasTakenAwayIsInterruptedAndItsOutcomeDiscarded() {
        worker.start();
        double before = metric("jobscheduler.worker.leases.lost");
        UUID job = send(queuedJob(LONG)).jobId();
        awaitStatus(job, "RUNNING");

        // As the recovery of a worker that seemed to be dead would do.
        dispatchAgain(job);
        jdbc.sql("UPDATE job_executions SET status = 'LOST', finished_at = now()").update();

        awaitQueueSettled();
        assertThat(metric("jobscheduler.worker.leases.lost") - before).isEqualTo(1);
        assertThat(row(job)).containsEntry("status", "QUEUED").containsEntry("last_error", null)
                .containsEntry("attempt_limit", 3);
        assertThat(execution(job)).containsEntry("status", "LOST");
    }

    @Test
    void shutdownWaitsForRunningJobsAndTakesNoMore() throws Exception {
        worker.start();
        List<UUID> jobs = new ArrayList<>();
        for (int i = 0; i < CAPACITY + 2; i++) {
            jobs.add(send(queuedJob("{\"durationMs\": 1200}")).jobId());
        }
        await().atMost(Duration.ofSeconds(15)).until(() -> count("jobs", "status = 'RUNNING'") == CAPACITY);

        CompletableFuture<Void> stop = CompletableFuture.runAsync(worker::stop);
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(20)).until(() ->
                workerRow(worker.workerId()).get("status").equals("DRAINING"));
        stop.join();

        assertThat(count("jobs", "status = 'SUCCEEDED'")).isEqualTo(CAPACITY);
        assertThat(count("jobs", "status = 'QUEUED' AND attempt = 0")).isEqualTo(2);
        await().atMost(Duration.ofSeconds(10)).until(() -> messages(MessagingTopology.JOBS_QUEUE) == 2);
        assertThat(workerRow(worker.workerId())).containsEntry("status", "STOPPED");
    }

    @Test
    void shutdownInterruptsJobsThatTakeTooLongAndReturnsThem() {
        worker.start();
        UUID job = send(queuedJob(LONG)).jobId();
        awaitStatus(job, "RUNNING");

        long start = System.nanoTime();
        worker.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("2 seconds to finish, then the interrupt")
                .isBetween(Duration.ofSeconds(2), Duration.ofSeconds(4));
        assertThat(row(job)).containsEntry("status", "RETRY_WAIT").containsEntry("attempt_limit", 4);
        assertThat(count("jobs", "next_run_at <= now()")).as("due at once").isEqualTo(1);
        assertThat(execution(job)).containsEntry("status", "INTERRUPTED");
        awaitQueueSettled();
    }

    @Test
    void shutdownDoesNotWaitForeverForAJobThatIgnoresIt() {
        worker.start();
        UUID job = send(queuedJob("{\"durationMs\": 8000, \"ignoreInterrupt\": true}")).jobId();
        awaitStatus(job, "RUNNING");

        long start = System.nanoTime();
        worker.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(7));
        assertThat(status(job)).as("left to its lease").isEqualTo("RUNNING");
        await().atMost(Duration.ofSeconds(5)).until(() ->
                admin.getQueueInfo(MessagingTopology.JOBS_QUEUE).getMessageCount() == 1);
        // Until the process ends, the handler may still finish. It owns the job, so its result counts.
        awaitStatus(job, "SUCCEEDED");
    }

    private Map<String, Object> workerRow(UUID id) {
        return jdbc.sql("SELECT * FROM workers WHERE id = ?").param(id).query().singleRow();
    }

    private double stuckSlots() {
        return metrics.get("jobscheduler.worker.slots.stuck").gauge().value();
    }
}
