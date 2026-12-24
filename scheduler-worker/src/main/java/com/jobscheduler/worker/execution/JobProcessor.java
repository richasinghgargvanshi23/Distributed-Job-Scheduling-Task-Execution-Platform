package com.jobscheduler.worker.execution;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.domain.ExecutionStatus;
import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.payload.InvalidPayloadException;
import com.jobscheduler.common.payload.JobPayload;
import com.jobscheduler.common.payload.PayloadValidator;
import com.jobscheduler.worker.config.WorkerProperties;
import com.jobscheduler.worker.handler.JobContext;
import com.jobscheduler.worker.handler.JobFailedException;
import com.jobscheduler.worker.handler.JobHandlers;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Takes one message through claiming, executing and recording. No transaction is open while a handler runs. */
@Component
public class JobProcessor {

    private static final Logger log = LoggerFactory.getLogger(JobProcessor.class);

    /** Up to the longest timeout, 15 minutes. Fixed, because each bucket is a series for every type and outcome. */
    private static final Duration[] EXECUTION_BUCKETS = Stream.of(
            50, 100, 250, 500, 1_000, 2_500, 5_000, 10_000, 20_000, 30_000, 60_000, 120_000, 300_000, 900_000)
            .map(Duration::ofMillis).toArray(Duration[]::new);
    private static final Duration[] DELAY_BUCKETS = Stream.of(
            250, 500, 1_000, 2_000, 5_000, 10_000, 30_000, 60_000, 90_000, 120_000, 300_000, 1_800_000)
            .map(Duration::ofMillis).toArray(Duration[]::new);
    private static final List<String> OUTCOMES =
            List.of("succeeded", "failed", "timed_out", "interrupted", "discarded");
    private static final List<String> MESSAGE_RESULTS = List.of("claimed", "outdated", "key_busy");

    private final JobStore store;
    private final RunningJobs runningJobs;
    private final PayloadValidator payloads;
    private final JobHandlers handlers;
    private final JsonMapper json;
    private final MeterRegistry metrics;
    private final Duration databaseRetryDelay;

    JobProcessor(JobStore store, RunningJobs runningJobs, PayloadValidator payloads, JobHandlers handlers,
            JsonMapper json, MeterRegistry metrics, WorkerProperties properties) {
        this.store = store;
        this.runningJobs = runningJobs;
        this.payloads = payloads;
        this.handlers = handlers;
        this.json = json;
        this.metrics = metrics;
        this.databaseRetryDelay = properties.databaseRetryDelay();
        // Series that exist before their first event, because rate() would miss that one.
        for (JobType type : JobType.values()) {
            retries(type.name());
            OUTCOMES.forEach(outcome -> executions(type.name(), outcome));
        }
        MESSAGE_RESULTS.forEach(this::messages);
        deadLetters(DeadLetterReason.ATTEMPTS_EXHAUSTED);
        deadLetters(DeadLetterReason.NON_RETRYABLE);
        startDelay();
    }

    private Timer executions(String type, String outcome) {
        return Timer.builder("jobscheduler.executions").tags("type", type, "outcome", outcome)
                .serviceLevelObjectives(EXECUTION_BUCKETS).register(metrics);
    }

    private Timer startDelay() {
        return Timer.builder("jobscheduler.jobs.start.delay")
                .serviceLevelObjectives(DELAY_BUCKETS).register(metrics);
    }

    private Counter retries(String type) {
        return metrics.counter("jobscheduler.executions.retries", "type", type);
    }

    private Counter messages(String result) {
        return metrics.counter("jobscheduler.worker.messages", "result", result);
    }

    private Counter deadLetters(DeadLetterReason reason) {
        return metrics.counter("jobscheduler.dead.letters", "reason", reason.name().toLowerCase(Locale.ROOT));
    }

    /** The database does not restrict the type, so an unknown one must not become a label. */
    private static String typeLabel(String type) {
        return knownType(type).map(JobType::name).orElse("unknown");
    }

    private static Optional<JobType> knownType(String type) {
        return Arrays.stream(JobType.values()).filter(known -> known.name().equals(type)).findAny();
    }

    /** @throws RuntimeException if the claim failed. The job has not been started, so the message can be returned. */
    public Handling process(JobMessage message, UUID workerId) {
        Optional<ClaimedJob> claimed;
        long claimStart = System.nanoTime();
        try {
            claimed = store.claim(message, workerId);
        } catch (DuplicateKeyException e) {
            if (!JobStore.isKeyBusy(e)) {
                throw e;
            }
            store.postpone(message);
            messages("key_busy").increment();
            log.info("Postponed the job, because another one with its concurrency key is running");
            return Handling.ACKNOWLEDGE;
        }
        if (claimed.isEmpty()) {
            messages("outdated").increment();
            log.info("Ignored an outdated message");
            return Handling.ACKNOWLEDGE;
        }
        messages("claimed").increment();
        startDelay().record(Duration.ofMillis(Math.max(0, Math.round(claimed.get().waitedSeconds() * 1000))));
        if (claimed.get().attempt() > 1) {
            retries(typeLabel(claimed.get().type())).increment();
        }
        MDC.put("attempt", String.valueOf(claimed.get().attempt()));
        try {
            return execute(claimed.get(), claimStart);
        } finally {
            MDC.remove("attempt");
        }
    }

    Handling execute(ClaimedJob job, long claimStart) {
        log.info("Started {} job", job.type());
        return runningJobs.track(job, claimStart, running -> {
            Outcome outcome = run(job, running);
            Optional<Recorded> recorded = recordUntilDone(job, outcome);
            if (recorded.isEmpty()) {
                log.error("Stopping without having recorded the outcome {}. The lease will run out", outcome.status());
                return Handling.RETURN;
            }
            report(job, outcome, recorded.get());
            return recorded.get() == Recorded.DEAD ? Handling.REJECT : Handling.ACKNOWLEDGE;
        });
    }

    private Outcome run(ClaimedJob job, RunningJob running) {
        long start = System.nanoTime();
        try {
            // An unknown type can only come from a newer control plane.
            Optional<JobType> type = knownType(job.type());
            if (type.isEmpty()) {
                running.handlerReturned();
                return Outcome.failed("This worker does not know the job type", false, since(start));
            }
            JobPayload payload = payloads.parse(type.get(), job.payload());
            Object result = handlers.execute(payload, new JobContext(job.jobId(), job.ownerId(), job.attempt(),
                    Duration.ofSeconds(job.timeoutSeconds())));
            Duration duration = since(start);
            // A result that comes too late does not count, or a timeout would only bind handlers that respect it.
            if (running.handlerReturned() == RunningJob.Interrupt.TIMEOUT) {
                return Outcome.timedOut(job.timeoutSeconds(), duration);
            }
            return Outcome.succeeded(json.writeValueAsString(result), duration);
        } catch (Throwable e) {
            // Even an Error must not cost the worker its slot.
            Duration duration = since(start);
            return switch (running.handlerReturned()) {
                case TIMEOUT -> Outcome.timedOut(job.timeoutSeconds(), duration);
                case SHUTDOWN -> Outcome.interrupted("The worker was shut down", duration);
                case LEASE_LOST -> Outcome.interrupted("The worker could not keep its lease", duration);
                case null -> failure(e, duration);
            };
        }
    }

    private static Outcome failure(Throwable e, Duration duration) {
        return switch (e) {
            case JobFailedException failed -> Outcome.failed(failed.getMessage(), failed.isRetryable(), duration);
            case InvalidPayloadException invalid -> Outcome.failed(invalid.getMessage(), false, duration);
            default -> {
                // The text of an unexpected exception may contain internals that the job's owner must not see.
                log.error("The handler failed unexpectedly", e);
                yield Outcome.failed("Unexpected " + e.getClass().getSimpleName(), true, duration);
            }
        };
    }

    /** The work is done, so its outcome is worth waiting for. The slot stays occupied, so no new work arrives. */
    private Optional<Recorded> recordUntilDone(ClaimedJob job, Outcome outcome) {
        while (true) {
            try {
                return Optional.of(store.record(job, outcome));
            } catch (DataIntegrityViolationException e) {
                if (outcome.status() != ExecutionStatus.SUCCEEDED) {
                    throw e;
                }
                // Repeating this could never succeed and would block the slot for good.
                log.error("The database rejected the result", e);
                outcome = Outcome.failed("The result could not be stored", false, outcome.duration());
                continue;
            } catch (RuntimeException e) {
                log.warn("Could not record the outcome, trying again in {}: {}", databaseRetryDelay, e.getMessage());
            }
            try {
                if (!runningJobs.pause(databaseRetryDelay)) {
                    return Optional.empty();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
    }

    private void report(ClaimedJob job, Outcome outcome, Recorded recorded) {
        String label = (recorded == Recorded.DISCARDED ? recorded.name() : outcome.status().name())
                .toLowerCase(Locale.ROOT);
        executions(typeLabel(job.type()), label).record(outcome.duration());
        if (recorded == Recorded.DEAD) {
            deadLetters(outcome.deadLetterReason()).increment();
        }
        if (recorded == Recorded.DISCARDED) {
            log.warn("Discarded the outcome {}, because the attempt no longer belongs to this worker",
                    outcome.status());
        } else if (outcome.status() == ExecutionStatus.SUCCEEDED) {
            log.info("Succeeded after {} ms", outcome.duration().toMillis());
        } else {
            log.warn("{} after {} ms, {}: {}", outcome.status(), outcome.duration().toMillis(),
                    recorded == Recorded.DEAD ? "the job is DEAD" : "the job will be repeated", outcome.error());
        }
    }

    private static Duration since(long start) {
        return Duration.ofNanos(System.nanoTime() - start);
    }
}
