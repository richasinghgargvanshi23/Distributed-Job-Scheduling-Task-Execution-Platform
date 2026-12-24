package com.jobscheduler.worker.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.worker.WorkerTest;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class WorkerMetricsIT extends WorkerTest {

    private static final Map<String, Set<String>> LABELS = Map.of(
            "type", Set.of("HTTP_REQUEST", "REPORT_GENERATION", "DATA_PROCESSING", "SIMULATED", "unknown"),
            "outcome", Set.of("succeeded", "failed", "timed_out", "interrupted", "discarded"),
            "result", Set.of("claimed", "outdated", "key_busy"),
            "reason", Set.of("attempts_exhausted", "non_retryable"));

    @Autowired
    private JobProcessor processor;

    private UUID workerId;

    @BeforeEach
    void registerWorker() {
        workerId = jdbc.sql("""
                INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'host', 4, 'ACTIVE')
                RETURNING id""").query(UUID.class).single();
    }

    @Test
    void countsAttemptsRetriesAndDeadLetters() {
        long succeeded = executions("SIMULATED", "succeeded").count();
        long failed = executions("SIMULATED", "failed").count();
        double retries = metric("jobscheduler.executions.retries", "type", "SIMULATED");
        double exhausted = metric("jobscheduler.dead.letters", "reason", "attempts_exhausted");

        processor.process(queuedJob("{\"durationMs\": 0}"), workerId);
        assertThat(executions("SIMULATED", "succeeded").count() - succeeded).isEqualTo(1);
        assertThat(metric("jobscheduler.executions.retries", "type", "SIMULATED") - retries)
                .as("a first attempt is no retry").isZero();

        JobMessage doomed = queuedJob("{\"durationMs\": 0, \"failUntilAttempt\": 100}");
        processor.process(doomed, workerId);
        processor.process(dispatchAgain(doomed.jobId()), workerId);
        assertThat(metric("jobscheduler.dead.letters", "reason", "attempts_exhausted") - exhausted)
                .as("still has an attempt left").isZero();
        processor.process(dispatchAgain(doomed.jobId()), workerId);

        assertThat(status(doomed.jobId())).isEqualTo("DEAD");
        assertThat(executions("SIMULATED", "failed").count() - failed).isEqualTo(3);
        assertThat(metric("jobscheduler.executions.retries", "type", "SIMULATED") - retries).isEqualTo(2);
        assertThat(metric("jobscheduler.dead.letters", "reason", "attempts_exhausted") - exhausted).isEqualTo(1);
    }

    @Test
    void countsTimeoutsAndInvalidJobsSeparately() {
        long timedOut = executions("SIMULATED", "timed_out").count();
        double invalid = metric("jobscheduler.dead.letters", "reason", "non_retryable");

        JobMessage slow = queuedJob("{\"durationMs\": 60000}");
        set(slow.jobId(), "timeout_seconds = 1");
        processor.process(slow, workerId);
        processor.process(queuedJob("{\"durationMs\": -1}"), workerId);

        assertThat(executions("SIMULATED", "timed_out").count() - timedOut).isEqualTo(1);
        assertThat(metric("jobscheduler.dead.letters", "reason", "non_retryable") - invalid).isEqualTo(1);
    }

    @Test
    void measuresTheTimeFromDueToStart() {
        Timer delay = metrics.get("jobscheduler.jobs.start.delay").timer();
        long count = delay.count();
        double seconds = delay.totalTime(TimeUnit.SECONDS);
        JobMessage job = queuedJob("{\"durationMs\": 0}");
        set(job.jobId(), "next_run_at = now() - interval '40 seconds'");

        processor.process(job, workerId);

        assertThat(delay.count() - count).isEqualTo(1);
        assertThat(delay.totalTime(TimeUnit.SECONDS) - seconds).isBetween(40.0, 50.0);
    }

    @Test
    void durationsHaveBucketsForPercentiles() {
        assertThat(Arrays.stream(executions("SIMULATED", "succeeded").takeSnapshot().histogramCounts())
                .map(CountAtBucket::bucket))
                .contains((double) Duration.ofMillis(50).toNanos(), (double) Duration.ofMinutes(15).toNanos());
    }

    @Test
    void labelsAreBoundedEvenForAnUnknownType() {
        processor.process(queuedJob("TYPE_OF_A_NEWER_VERSION", "{}"), workerId);

        assertThat(executions("unknown", "failed").count()).isPositive();
        for (Meter meter : metrics.getMeters()) {
            if (meter.getId().getName().startsWith("jobscheduler.")) {
                for (Tag tag : meter.getId().getTags()) {
                    assertThat(LABELS).as(meter.getId().toString()).containsKey(tag.getKey());
                    assertThat(LABELS.get(tag.getKey())).as(meter.getId().toString()).contains(tag.getValue());
                }
            }
        }
    }

    private Timer executions(String type, String outcome) {
        return metrics.get("jobscheduler.executions").tags("type", type, "outcome", outcome).timer();
    }
}
