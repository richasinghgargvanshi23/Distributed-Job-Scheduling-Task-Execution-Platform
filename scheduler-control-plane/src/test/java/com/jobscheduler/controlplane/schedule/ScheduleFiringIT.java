package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

@ExtendWith(OutputCaptureExtension.class)
class ScheduleFiringIT extends ScheduleTest {

    @Test
    void createsTheDescribedJob() throws Exception {
        UUID id = created(interval("job", job("name", "report", "priority", 8, "timeoutSeconds", 20,
                "concurrencyKey", "k", "retry", java.util.Map.of("maxAttempts", 7))));
        Instant planned = makeDue(id, 5);

        poller.poll();

        JsonNode job = body(get("/api/v1/jobs/" + onlyJobOf(id), asha));
        assertThat(job.path("name").asString()).isEqualTo("report");
        assertThat(job.path("type").asString()).isEqualTo("SIMULATED");
        assertThat(job.path("payload")).isEqualTo(json.readTree("{\"durationMs\": 5}"));
        assertThat(job.path("priority").asInt()).isEqualTo(8);
        assertThat(job.path("timeoutSeconds").asInt()).isEqualTo(20);
        assertThat(job.path("concurrencyKey").asString()).isEqualTo("k");
        assertThat(job.path("retry").path("maxAttempts").asInt()).isEqualTo(7);
        assertThat(job.path("status").asString()).isEqualTo("SCHEDULED");
        assertThat(Instant.parse(job.path("scheduledFor").asString())).isEqualTo(planned);
        assertThat(Instant.parse(job.path("nextRunAt").asString())).isEqualTo(planned);
        assertThat(job.path("correlationId").asString()).isNotBlank();
        assertProblem(get("/api/v1/jobs/" + onlyJobOf(id), ravi), 404, "NOT_FOUND");
    }

    @Test
    void jobTakesTheScheduleNameByDefault() throws Exception {
        UUID id = created(interval());
        makeDue(id, 5);

        poller.poll();

        assertThat(body(get("/api/v1/jobs/" + onlyJobOf(id), asha)).path("name").asString()).isEqualTo("often");
    }

    @Test
    void firingPlansTheNextTimeAndIsNotAnEdit() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 5);

        poller.poll();

        JsonNode schedule = schedule(id);
        assertThat(nextFireAt(id)).isEqualTo(planned.plusSeconds(3600));
        assertThat(Instant.parse(schedule.path("lastFiredAt").asString())).isAfter(planned);
        assertThat(schedule.path("version").asInt()).as("a version read earlier stays valid").isZero();
    }

    @Test
    void doesNotFireEarly() throws Exception {
        UUID id = created(interval());
        jdbc.sql("UPDATE job_schedules SET next_fire_at = now() + interval '2 seconds'").update();
        poller.poll();
        assertThat(firings(id)).isEmpty();

        jdbc.sql("UPDATE job_schedules SET next_fire_at = now()").update();
        poller.poll();
        assertThat(firings(id)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 3 * 3600 + 5, 30 * 24 * 3600})
    void fireOnceMakesUpForAllMissedTimesWithOneJob(int secondsLate) throws Exception {
        UUID id = created(interval("misfirePolicy", "FIRE_ONCE"));
        Instant planned = makeDue(id, secondsLate);

        poller.poll();
        poller.poll();

        assertThat(firings(id)).containsExactly(planned);
        assertNextOnOriginalTimes(id, planned);
    }

    @ParameterizedTest
    @CsvSource({"5, 1", "20, 1", "40, 0", "10805, 0"})
    void misfirePolicySkipDropsOnlyFiringsBeyondTheGrace(int secondsLate, int expectedJobs) throws Exception {
        UUID id = created(interval("misfirePolicy", "SKIP"));
        Instant planned = makeDue(id, secondsLate);

        poller.poll();

        assertThat(firings(id)).hasSize(expectedJobs);
        assertNextOnOriginalTimes(id, planned);
        assertThat(schedule(id).path("lastFiredAt").isNull()).isEqualTo(expectedJobs == 0);
    }

    @Test
    void missedCronTimesAreMadeUpForOnceAndTheNextIsInTheFuture() throws Exception {
        UUID id = created(cron("0 0 2 * * *", "Asia/Kolkata"));
        makeDue(id, 3 * 24 * 3600);

        poller.poll();

        assertThat(firings(id)).hasSize(1);
        assertThat(nextFireAt(id)).isAfter(databaseTime());
        assertThat(nextFireAt(id).toString()).endsWith("T20:30:00Z");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SCHEDULED", "RETRY_WAIT"})
    void overlapPolicySkipWaitsForAnUnfinishedJob(String status) throws Exception {
        UUID id = created(interval("overlapPolicy", "SKIP"));
        makeDue(id, 10);
        poller.poll();
        setJobStatus(status);
        Instant planned = makeDue(id, 5);

        poller.poll();

        assertThat(firings(id)).hasSize(1);
        assertThat(nextFireAt(id)).as("the firing is skipped, not postponed").isEqualTo(planned.plusSeconds(3600));
    }

    @Test
    void overlapPolicySkipWaitsForAQueuedOrRunningJob() throws Exception {
        UUID id = created(interval("overlapPolicy", "SKIP"));
        makeDue(id, 10);
        poller.poll();
        for (String change : List.of(
                "status = 'QUEUED', dispatch_id = uuidv7(), queued_at = now()",
                "status = 'RUNNING', attempt = 1, lease_expires_at = now(), deadline_at = now(), worker_id = w.id")) {
            jdbc.sql("WITH w AS (INSERT INTO workers (id, hostname, capacity, status) "
                    + "VALUES (uuidv7(), 'h', 1, 'ACTIVE') RETURNING id) UPDATE jobs SET " + change + " FROM w").update();
            makeDue(id, 5);
            poller.poll();
            assertThat(firings(id)).as(change).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "DEAD", "CANCELLED"})
    void overlapPolicySkipFiresAfterTheJobHasFinished(String status) throws Exception {
        UUID id = created(interval("overlapPolicy", "SKIP"));
        makeDue(id, 10);
        poller.poll();
        setJobStatus(status);
        makeDue(id, 5);

        poller.poll();

        assertThat(firings(id)).hasSize(2);
    }

    @Test
    void overlapPolicyAllowFiresRegardless() throws Exception {
        UUID id = created(interval("overlapPolicy", "ALLOW"));
        makeDue(id, 10);
        poller.poll();
        makeDue(id, 5);

        poller.poll();

        assertThat(firings(id)).hasSize(2);
    }

    @Test
    void unfinishedJobPreventsOverlap() throws Exception {
        checkUnfinishedJobPreventsOverlap();
    }

    @Test
    void unfinishedJobsOfOtherSchedulesDoNotMatter() throws Exception {
        UUID first = created(interval("name", "a", "overlapPolicy", "SKIP"));
        makeDue(first, 5);
        poller.poll();
        UUID second = created(interval("name", "b", "overlapPolicy", "SKIP"));
        makeDue(second, 5);

        poller.poll();

        assertThat(firings(second)).hasSize(1);
    }

    @Test
    void oneDefectiveScheduleDoesNotHoldUpTheOthers(CapturedOutput output) throws Exception {
        UUID defective = created(interval("name", "defective"));
        UUID healthy = created(interval("name", "healthy"));
        Instant planned = makeDue(defective, 60);
        makeDue(healthy, 5);
        jdbc.sql("UPDATE job_schedules SET job_template = '{}' WHERE id = ?").param(defective).update();

        poller.poll();

        assertThat(firings(healthy)).hasSize(1);
        assertThat(firings(defective)).isEmpty();
        assertThat(jdbc.sql("SELECT next_fire_at FROM job_schedules WHERE id = ?").param(defective)
                .query(java.time.OffsetDateTime.class).single().toInstant()).as("still due").isEqualTo(planned);
        assertThat(output).contains("Schedule " + defective + " could not be fired");
    }

    private UUID onlyJobOf(UUID scheduleId) {
        return jdbc.sql("SELECT id FROM jobs WHERE schedule_id = ?").param(scheduleId).query(UUID.class).single();
    }

    private void assertNextOnOriginalTimes(UUID id, Instant planned) throws Exception {
        Instant next = nextFireAt(id);
        assertThat(next).isAfter(databaseTime()).isBefore(databaseTime().plusSeconds(3601));
        assertThat(Duration.between(planned, next).toMillis() % 3_600_000).isZero();
    }
}
