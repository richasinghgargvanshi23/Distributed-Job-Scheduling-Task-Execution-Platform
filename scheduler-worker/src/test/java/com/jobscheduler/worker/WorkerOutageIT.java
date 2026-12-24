package com.jobscheduler.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class WorkerOutageIT extends WorkerTest {

    @Test
    void databaseOutageBeforeTheClaimOnlyDelaysTheJob(CapturedOutput output) {
        workerLifecycle.start();
        awaitConsumers();
        JobMessage job = queuedJob("{\"durationMs\": 0}");
        freeze(postgres);
        try {
            send(job);
            awaitLogs(output, "Could not claim the job", 3);
        } finally {
            unfreeze(postgres);
        }

        awaitStatusAfterOutage(job.jobId(), "SUCCEEDED");
        awaitQueueSettled();

        assertThat(row(job.jobId())).containsEntry("attempt", 1);
        assertThat(executions(job.jobId())).hasSize(1);
    }

    @Test
    void resultIsRecordedOnceTheDatabaseReturns(CapturedOutput output) {
        workerLifecycle.start();
        UUID job = send(queuedJob("{\"durationMs\": 1000}")).jobId();
        awaitStatus(job, "RUNNING");
        freeze(postgres);
        try {
            awaitLogs(output, "Could not record the outcome", 2);
        } finally {
            unfreeze(postgres);
        }

        awaitStatusAfterOutage(job, "SUCCEEDED");
        awaitQueueSettled();

        assertThat(execution(job)).containsEntry("status", "SUCCEEDED");
        assertThat((Long) execution(job).get("duration_ms")).as("without the outage").isLessThan(3000);
        assertThat(output).doesNotContain("Discarded the outcome");
    }

    @Test
    void runningJobSurvivesABrokerRestartAndRunsOnce() throws Exception {
        workerLifecycle.start();
        double before = metric("jobscheduler.worker.messages", "result", "outdated");
        UUID job = send(queuedJob("{\"durationMs\": 4000}")).jobId();
        awaitStatus(job, "RUNNING");
        rabbitmqctl("stop_app");
        rabbitmqctl("start_app");
        awaitBroker();

        awaitStatus(job, "SUCCEEDED");
        awaitConsumers();
        awaitQueueSettled();

        assertThat(executions(job)).hasSize(1);
        assertThat(metric("jobscheduler.worker.messages", "result", "outdated") - before)
                .as("the unacknowledged message came back").isEqualTo(1);
        awaitStatus(send(queuedJob("{\"durationMs\": 0}")).jobId(), "SUCCEEDED");
    }

    @Test
    void workerThatStartsWithoutABrokerBeginsWhenItReturns(CapturedOutput output) throws Exception {
        JobMessage job = send(queuedJob("{\"durationMs\": 0}"));
        rabbitmqctl("stop_app");
        try {
            workerLifecycle.start();
            assertThat(count("workers", "status = 'ACTIVE'")).isEqualTo(1);
        } finally {
            rabbitmqctl("start_app");
        }

        awaitStatus(job.jobId(), "SUCCEEDED");
        awaitConsumers();
        assertThat(output).contains("Not receiving jobs", "Receiving jobs again")
                .doesNotContain("Consumer raised exception");
    }

    private void awaitConsumers() {
        await().atMost(Duration.ofSeconds(40)).ignoreExceptions().until(() -> consumers() == CAPACITY);
    }

    private static void awaitLogs(CapturedOutput output, String text, int times) {
        await().atMost(Duration.ofSeconds(30)).until(() -> output.toString().split(text, -1).length > times);
    }

    private void awaitStatusAfterOutage(UUID job, String status) {
        await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until(() -> status(job).equals(status));
    }
}
