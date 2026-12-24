package com.jobscheduler.controlplane.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.controlplane.MessagingTest;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

class PlatformMonitoringIT extends MessagingTest {

    /** Everything that may ever be a label of the platform's own metrics. */
    private static final Map<String, Set<String>> LABELS = Map.of(
            "status", Set.of("scheduled", "retry_wait", "queued", "running", "active", "draining"),
            "dependency", Set.of("postgresql", "rabbitmq", "redis"),
            "type", Set.of("HTTP_REQUEST", "REPORT_GENERATION", "DATA_PROCESSING", "SIMULATED"),
            "outcome", Set.of("confirmed", "unroutable", "rejected", "timed_out", "not_sent"),
            "attempt", Set.of("lost", "timed_out"),
            "reason", Set.of("attempts_exhausted", "non_retryable", "delivery_limit", "malformed_message"),
            "task", Set.of("lost-dispatches", "worker-failures"),
            "result", Set.of("fired", "missed", "overlapped", "completed", "skipped", "lost"));

    private static final Map<String, Object> JOB =
            Map.of("name", "job", "type", "SIMULATED", "payload", Map.of("durationMs", 5));

    @Autowired
    private PlatformMetrics platform;

    @Autowired
    private MeterRegistry registry;

    private String user;
    private String admin;

    @BeforeEach
    void createTokens() {
        user = token(owner);
        admin = token(user("root", Role.ADMIN));
    }

    @Test
    void gaugesShowUnfinishedJobsLiveWorkersAndOpenDeadLetters() {
        insertJobs("SCHEDULED", 3, "now() + interval '1 hour'");
        insertJobs("RETRY_WAIT", 2, "now() - interval '90 seconds'");
        insertJobs("SUCCEEDED", 4, "now() - interval '1 day'");
        insertQueuedJob();
        jdbc.sql("""
                INSERT INTO workers (id, hostname, capacity, status)
                SELECT uuidv7(), 'host', 4, s FROM unnest(ARRAY['ACTIVE', 'ACTIVE', 'DRAINING', 'DEAD', 'STOPPED']) s
                """).update();
        jdbc.sql("DELETE FROM dead_letters").update();
        jdbc.sql("""
                INSERT INTO dead_letters (id, reason, detail, raw_message)
                VALUES (uuidv7(), 'MALFORMED_MESSAGE', 'detail', 'x'), (uuidv7(), 'MALFORMED_MESSAGE', 'detail', 'y')
                """).update();
        jdbc.sql("""
                UPDATE dead_letters SET resolution = 'DISMISSED', resolved_at = now(), resolved_by = ?
                WHERE raw_message = 'y'""").param(owner.getId()).update();

        platform.sample();

        assertThat(gauge("jobscheduler.jobs", "status", "scheduled")).isEqualTo(3);
        assertThat(gauge("jobscheduler.jobs", "status", "retry_wait")).isEqualTo(2);
        assertThat(gauge("jobscheduler.jobs", "status", "queued")).isEqualTo(1);
        assertThat(gauge("jobscheduler.jobs", "status", "running")).isZero();
        assertThat(gauge("jobscheduler.jobs.oldest.due.seconds")).as("not the finished ones").isBetween(90.0, 120.0);
        assertThat(gauge("jobscheduler.workers", "status", "active")).isEqualTo(2);
        assertThat(gauge("jobscheduler.workers", "status", "draining")).isEqualTo(1);
        assertThat(gauge("jobscheduler.dead.letters.open")).isEqualTo(1);
        for (String dependency : LABELS.get("dependency")) {
            assertThat(gauge("jobscheduler.dependency.up", "dependency", dependency)).as(dependency).isEqualTo(1);
        }
    }

    @Test
    void futureJobsAreNotOverdue() {
        insertJobs("SCHEDULED", 1, "now() + interval '1 hour'");
        platform.sample();
        assertThat(gauge("jobscheduler.jobs.oldest.due.seconds")).isZero();
    }

    @Test
    void submissionsCountEachNewJobOnce() {
        double before = metric("jobscheduler.jobs.submitted", "type", "SIMULATED");

        assertThat(send(HttpMethod.POST, "/api/v1/jobs", user, JOB, "Idempotency-Key", "k").getStatus()).isEqualTo(201);
        assertThat(send(HttpMethod.POST, "/api/v1/jobs", user, JOB, "Idempotency-Key", "k").getStatus()).isEqualTo(200);
        assertThat(send(HttpMethod.POST, "/api/v1/jobs", user, with(JOB, "priority", 99)).getStatus()).isEqualTo(400);

        assertThat(metric("jobscheduler.jobs.submitted", "type", "SIMULATED") - before).isEqualTo(1);
    }

    @Test
    void labelsAreBoundedAndEverySeriesExistsBeforeItsFirstEvent() throws Exception {
        for (int i = 0; i < 3; i++) {
            send(HttpMethod.POST, "/api/v1/jobs", user, with(JOB, "name", "job-" + i, "concurrencyKey", "key-" + i));
        }
        platform.sample();

        Map<String, Integer> series = new TreeMap<>();
        for (Meter meter : registry.getMeters()) {
            if (meter.getId().getName().startsWith("jobscheduler.")) {
                series.merge(meter.getId().getName(), 1, Integer::sum);
                for (Tag tag : meter.getId().getTags()) {
                    assertThat(LABELS).as(meter.getId().toString()).containsKey(tag.getKey());
                    assertThat(LABELS.get(tag.getKey())).as(meter.getId().toString()).contains(tag.getValue());
                }
            }
        }

        assertThat(series).containsEntry("jobscheduler.jobs.submitted", 4)
                .containsEntry("jobscheduler.schedule.firings", 3)
                .containsEntry("jobscheduler.dispatch.messages", 5)
                .containsEntry("jobscheduler.dispatch.recovered", 1)
                .containsEntry("jobscheduler.jobs.recovered", 2)
                .containsEntry("jobscheduler.workers.died", 1)
                .containsEntry("jobscheduler.dead.letters", 4);
    }

    @Test
    void statsCountEveryStatusWithoutDeletedJobs() throws Exception {
        insertJobs("SCHEDULED", 2, "TIMESTAMPTZ '2026-01-02T03:04:05Z'");
        insertJobs("SUCCEEDED", 3, "now()");
        jdbc.sql("UPDATE jobs SET deleted_at = now(), deleted_by = ? WHERE id = "
                + "(SELECT id FROM jobs WHERE status = 'SUCCEEDED' LIMIT 1)").param(owner.getId()).update();

        JsonNode stats = body(get("/api/v1/stats", admin));

        assertThat(stats.path("jobs").path("SCHEDULED").asInt()).isEqualTo(2);
        assertThat(stats.path("jobs").path("SUCCEEDED").asInt()).isEqualTo(2);
        assertThat(stats.path("jobs").path("DEAD").asInt(-1)).as("present although zero").isZero();
        assertThat(Instant.parse(stats.path("oldestDueAt").asString())).isEqualTo("2026-01-02T03:04:05Z");
    }

    @Test
    void statsOfAnIdlePlatformHaveNoOldestJob() throws Exception {
        assertThat(body(get("/api/v1/stats", admin)).path("oldestDueAt").isNull()).isTrue();
    }

    @Test
    void queuesShowWaitingMessages() {
        rabbit.convertAndSend("", "jobs.queue", "first");
        rabbit.convertAndSend("", "jobs.queue", "second");

        // The broker's statistics follow with a short delay.
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            JsonNode queues = body(get("/api/v1/queues", admin)).path("items");
            assertThat(queues.size()).isEqualTo(2);
            assertThat(queues.get(0).path("name").asString()).isEqualTo("jobs.queue");
            assertThat(queues.get(0).path("messages").asInt()).isEqualTo(2);
            assertThat(queues.get(0).path("consumers").asInt(-1)).isZero();
            assertThat(queues.get(1).path("name").asString()).isEqualTo("jobs.dlq");
            assertThat(queues.get(1).path("messages").asInt(-1)).isZero();
        });
    }

    private void insertJobs(String status, int count, String nextRunAt) {
        jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt_limit, correlation_id)
                SELECT uuidv7(), ?, 'job', 'SIMULATED', '{}', ?, %s, 3, 'c' FROM generate_series(1, ?)"""
                .formatted(nextRunAt)).params(owner.getId(), status, count).update();
    }

    private double gauge(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }
}
