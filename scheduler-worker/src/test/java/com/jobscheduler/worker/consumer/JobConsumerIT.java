package com.jobscheduler.worker.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.worker.WorkerTest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.core.Message;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** From the queue to the recorded result, with one running worker. */
@ExtendWith(OutputCaptureExtension.class)
class JobConsumerIT extends WorkerTest {

    private static final String MESSAGES = "jobscheduler.worker.messages";

    @Test
    void executesEachJobTypeAndRecordsItsResult() {
        workerLifecycle.start();
        UUID data = send(queuedJob("DATA_PROCESSING", "{\"records\": 1000, \"seed\": 42}")).jobId();
        UUID simulated = send(queuedJob("{\"durationMs\": 100}")).jobId();
        UUID report = send(queuedJob("REPORT_GENERATION",
                "{\"from\": \"2026-01-01T00:00:00Z\", \"to\": \"2026-12-31T00:00:00Z\"}")).jobId();

        for (UUID job : List.of(data, simulated, report)) {
            awaitStatus(job, "SUCCEEDED");
        }
        awaitQueueSettled();

        assertThat(row(data).get("result").toString()).contains("\"records\": 1000", "\"sha256\"");
        assertThat(row(simulated).get("result")).hasToString("{\"attempt\": 1, \"durationMs\": 100}");
        assertThat(row(report).get("result").toString()).contains("type,status,jobs,attempts");
        assertThat(execution(simulated)).containsEntry("status", "SUCCEEDED");
        assertThat((Long) execution(simulated).get("duration_ms")).isBetween(100L, 5000L);
        assertThat(metrics.get("jobscheduler.executions").tags("type", "SIMULATED", "outcome", "succeeded")
                .timer().count()).isPositive();
    }

    @Test
    void usesEverySlotButNeverMore() {
        workerLifecycle.start();
        for (int i = 0; i < 20; i++) {
            send(queuedJob("{\"durationMs\": 200}"));
        }
        List<Integer> running = new ArrayList<>();
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20)).until(() -> {
            running.add(count("jobs", "status = 'RUNNING'"));
            return count("jobs", "status = 'SUCCEEDED'") == 20;
        });

        assertThat(running).contains(CAPACITY).allMatch(jobs -> jobs <= CAPACITY);
        assertThat(count("job_executions", "attempt = 1")).isEqualTo(20);
    }

    @Test
    void holdsOnlyAsManyMessagesAsItHasSlots() {
        workerLifecycle.start();
        for (int i = 0; i < CAPACITY + 3; i++) {
            send(queuedJob(LONG));
        }
        await().atMost(Duration.ofSeconds(15)).until(() -> count("jobs", "status = 'RUNNING'") == CAPACITY);

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(5)).until(() ->
                admin.getQueueInfo(MessagingTopology.JOBS_QUEUE).getMessageCount() == 3);
    }

    @Test
    void messageDeliveredManyTimesRunsTheJobOnce() {
        double before = metric(MESSAGES, "result", "outdated");
        JobMessage job = queuedJob("{\"durationMs\": 300}");
        for (int i = 0; i < 10; i++) {
            send(job);
        }
        workerLifecycle.start();

        awaitStatus(job.jobId(), "SUCCEEDED");
        awaitQueueSettled();

        assertThat(row(job.jobId())).containsEntry("attempt", 1);
        assertThat(executions(job.jobId())).hasSize(1);
        assertThat(metric(MESSAGES, "result", "outdated") - before).isEqualTo(9);
    }

    @Test
    void outdatedMessagesAreDroppedWithoutTouchingTheJob() throws Exception {
        JobMessage cancelled = queuedJob("{\"durationMs\": 0}");
        set(cancelled.jobId(), "status = 'CANCELLED'");
        JobMessage replaced = queuedJob("{\"durationMs\": 0}");
        set(replaced.jobId(), "dispatch_id = uuidv7()");
        for (JobMessage message : List.of(cancelled, replaced,
                new JobMessage(UUID.randomUUID(), UUID.randomUUID(), "unknown job"))) {
            send(message);
        }
        workerLifecycle.start();

        awaitQueueSettled();

        assertThat(status(cancelled.jobId())).isEqualTo("CANCELLED");
        assertThat(status(replaced.jobId())).isEqualTo("QUEUED");
        assertThat(count("job_executions", "true")).isZero();
        assertThat(messages(MessagingTopology.DEAD_LETTER_QUEUE)).isZero();
    }

    @Test
    void malformedMessageGoesToTheDeadLetterQueueAndTheWorkerContinues() {
        workerLifecycle.start();
        rabbit.send(MessagingTopology.JOBS_EXCHANGE, MessagingTopology.JOBS_ROUTING_KEY,
                new Message("nonsense".getBytes(StandardCharsets.UTF_8)));

        Message dead = rabbit.receive(MessagingTopology.DEAD_LETTER_QUEUE, 10_000);

        assertThat(dead).isNotNull();
        assertThat(dead.getBody()).asString().isEqualTo("nonsense");
        awaitStatus(send(queuedJob("{\"durationMs\": 0}")).jobId(), "SUCCEEDED");
    }

    @Test
    void failedJobWaitsForItsNextAttemptAndThenSucceeds() {
        workerLifecycle.start();
        UUID job = send(queuedJob("{\"durationMs\": 0, \"failUntilAttempt\": 2}")).jobId();
        awaitStatus(job, "RETRY_WAIT");
        assertThat(row(job)).containsEntry("last_error", "Simulated failure of attempt 1");
        awaitQueueSettled();

        send(dispatchAgain(job));

        awaitStatus(job, "SUCCEEDED");
        assertThat(row(job)).containsEntry("attempt", 2).containsEntry("last_error", null);
        assertThat(executions(job)).extracting(execution -> execution.get("status"))
                .containsExactly("FAILED", "SUCCEEDED");
    }

    @Test
    void invalidPayloadAndUnknownTypeEndTheJobWithoutRetry() {
        workerLifecycle.start();
        UUID invalid = send(queuedJob("DATA_PROCESSING", "{\"records\": 0, \"seed\": 1}")).jobId();
        UUID unknown = send(queuedJob("FROM_THE_FUTURE", "{}")).jobId();
        awaitStatus(invalid, "DEAD");
        awaitStatus(unknown, "DEAD");

        assertThat(row(invalid).get("last_error").toString())
                .isEqualTo("Invalid payload: records must be greater than or equal to 1");
        assertThat(row(unknown)).containsEntry("last_error", "This worker does not know the job type");
        assertThat(count("dead_letters", "reason = 'NON_RETRYABLE'")).isEqualTo(2);
        assertThat(rabbit.receive(MessagingTopology.DEAD_LETTER_QUEUE, 10_000)).isNotNull();
    }

    @Test
    void jobsWithTheSameConcurrencyKeyDoNotRunTogether() {
        workerLifecycle.start();
        JobMessage running = queuedJob("{\"durationMs\": 1500}");
        JobMessage waiting = queuedJob("{\"durationMs\": 0}");
        set(running.jobId(), "concurrency_key = 'k'");
        set(waiting.jobId(), "concurrency_key = 'k'");
        send(running);
        awaitStatus(running.jobId(), "RUNNING");
        send(waiting);
        awaitStatus(waiting.jobId(), "SCHEDULED");
        awaitStatus(running.jobId(), "SUCCEEDED");

        send(dispatchAgain(waiting.jobId()));

        awaitStatus(waiting.jobId(), "SUCCEEDED");
        assertThat(row(waiting.jobId())).as("waiting costs no attempt").containsEntry("attempt", 1);
    }

    @Test
    void logLinesNameJobAttemptAndRequest(CapturedOutput output) {
        workerLifecycle.start();
        UUID job = send(queuedJob("{\"durationMs\": 0}")).jobId();
        awaitStatus(job, "SUCCEEDED");
        await().atMost(Duration.ofSeconds(5)).until(() -> output.toString().contains("Succeeded after"));

        assertThat(output.toString().lines().filter(line -> line.contains("Succeeded after")))
                .allMatch(line -> line.contains(job.toString()) && line.contains("corr-1"));
    }
}
