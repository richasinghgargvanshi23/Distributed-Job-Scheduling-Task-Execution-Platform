package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

class ScheduleApiIT extends ScheduleTest {

    @Test
    void createsAnIntervalScheduleWithDefaults() throws Exception {
        MockHttpServletResponse response =
                create(asha, Map.of("name", "often", "intervalSeconds", 60, "job", job()));

        assertThat(response.getStatus()).isEqualTo(201);
        JsonNode schedule = body(response);
        assertThat(response.getHeader("Location")).isEqualTo(SCHEDULES + "/" + schedule.path("id").asString());
        assertThat(schedule.path("cron").isNull()).isTrue();
        assertThat(schedule.path("intervalSeconds").asInt()).isEqualTo(60);
        assertThat(schedule.path("timezone").asString()).isEqualTo("UTC");
        assertThat(schedule.path("overlapPolicy").asString()).isEqualTo("SKIP");
        assertThat(schedule.path("misfirePolicy").asString()).isEqualTo("FIRE_ONCE");
        assertThat(schedule.path("enabled").asBoolean()).isTrue();
        assertThat(schedule.path("lastFiredAt").isNull()).isTrue();
        assertThat(schedule.path("version").asInt()).isZero();
        assertThat(Instant.parse(schedule.path("nextFireAt").asString()))
                .isCloseTo(databaseTime().plusSeconds(60), within(5, ChronoUnit.SECONDS));
        assertThat(schedule.path("job")).isEqualTo(json.readTree("""
                {"name":null,"type":"SIMULATED","payload":{"durationMs":5},"priority":5,"timeoutSeconds":300,
                 "retry":{"maxAttempts":3,"initialDelayMs":1000,"multiplier":2.00,"maxDelayMs":300000},
                 "concurrencyKey":null}"""));
        assertThat(schedule(UUID.fromString(schedule.path("id").asString()))).isEqualTo(schedule);
    }

    @Test
    void createsACronScheduleInItsTimeZone() throws Exception {
        UUID id = created(cron("0 0 2 * * *", "Asia/Kolkata"));

        // 02:00 in India is 20:30 UTC on the day before.
        assertThat(nextFireAt(id).toString()).endsWith("T20:30:00Z");
        assertThat(nextFireAt(id)).isAfter(databaseTime()).isBefore(databaseTime().plus(1, ChronoUnit.DAYS));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            name            | " "                          | name
            name            | null                         | name
            cron            | "0 0 2 * * *"                | intervalSeconds
            intervalSeconds | null                         | cron
            intervalSeconds | 9                            | intervalSeconds
            intervalSeconds | 31536001                     | intervalSeconds
            timezone        | "Mars/Base"                  | timezone
            overlapPolicy   | "QUEUE"                      | overlapPolicy
            misfirePolicy   | "FIRE_ALL"                   | misfirePolicy
            job             | null                         | job
            job             | {"type": "SIMULATED"}        | job.payload
            job             | {"type": "SHELL", "payload": {}}                              | job.type
            job             | {"type": "SIMULATED", "payload": {"durationMs": -1}}          | job.payload.durationMs
            job             | {"type": "SIMULATED", "payload": {"durationMs": 1}, "priority": 10} | job.priority
            job             | {"type": "SIMULATED", "payload": {"durationMs": 1}, "name": ""}     | job.name
            job             | {"type": "SIMULATED", "payload": {"durationMs": 1}, "retry": {"initialDelayMs": 5, "maxDelayMs": 1}} | job.retry.maxDelayMs
            """)
    void rejectsInvalidFields(String field, String value, String problem) throws Exception {
        MockHttpServletResponse response = create(asha, interval(field, json.readTree(value)));

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(body(response).path("errors")).singleElement()
                .satisfies(error -> assertThat(error.path("field").asString()).isEqualTo(problem));
        assertThat(jdbc.sql("SELECT count(*) FROM job_schedules").query(Integer.class).single()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0 0 25 * * *", "0 0 2 * *", "0 0 0 31 2 *", "* * * * * *"})
    void rejectsInvalidCron(String cron) throws Exception {
        MockHttpServletResponse response = create(asha, cron(cron, "UTC"));

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(body(response).path("errors").path(0).path("field").asString()).isEqualTo("cron");
    }

    @Test
    void namesAreUniquePerOwner() throws Exception {
        UUID first = created(interval());
        UUID second = created(interval("name", "other"));

        assertProblem(create(asha, interval()), 409, "SCHEDULE_EXISTS");
        assertProblem(update(asha, second, Map.of("version", 0, "name", "often")), 409, "SCHEDULE_EXISTS");
        assertThat(create(ravi, interval()).getStatus()).isEqualTo(201);
        assertThat(schedule(first).path("name").asString()).isEqualTo("often");
        assertThat(schedule(second).path("name").asString()).isEqualTo("other");
    }

    @Test
    void concurrentCreationWithOneNameCreatesOneSchedule() throws Exception {
        List<MockHttpServletResponse> responses = concurrently(8, () -> create(asha, interval()));

        assertThat(responses).extracting(MockHttpServletResponse::getStatus)
                .containsOnlyOnce(201).containsOnly(201, 409);
    }

    @Test
    void listsOwnSchedulesNewestFirstInPages() throws Exception {
        UUID first = created(interval("name", "a"));
        UUID second = created(interval("name", "b"));
        UUID third = created(interval("name", "c"));
        create(ravi, interval());

        JsonNode page = body(get(SCHEDULES + "?size=2", asha));
        assertThat(ids(page)).containsExactly(third.toString(), second.toString());
        assertThat(page.path("totalItems").asInt()).isEqualTo(3);
        assertThat(page.path("items").path(0).has("job")).isFalse();
        assertThat(ids(body(get(SCHEDULES + "?size=2&page=1", asha)))).containsExactly(first.toString());
        assertThat(body(get(SCHEDULES, admin)).path("totalItems").asInt()).isEqualTo(4);
        assertProblem(get(SCHEDULES + "?size=101", asha), 400, "VALIDATION_FAILED");
    }

    @Test
    void foreignSchedulesLookMissing() throws Exception {
        UUID id = created(interval());

        assertProblem(get(SCHEDULES + "/" + id, ravi), 404, "NOT_FOUND");
        assertProblem(update(ravi, id, Map.of("version", 0, "name", "stolen")), 404, "NOT_FOUND");
        assertProblem(act(ravi, id, "pause"), 404, "NOT_FOUND");
        assertProblem(act(ravi, id, "resume"), 404, "NOT_FOUND");
        assertProblem(delete(ravi, id), 404, "NOT_FOUND");
        assertThat(schedule(id).path("version").asInt()).isZero();
        assertProblem(get(SCHEDULES, null), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    void administratorsReadButDoNotChangeForeignSchedules() throws Exception {
        UUID id = created(interval());

        assertThat(get(SCHEDULES + "/" + id, admin).getStatus()).isEqualTo(200);
        assertProblem(update(admin, id, Map.of("version", 0, "name", "x")), 403, "ACCESS_DENIED");
        assertProblem(act(admin, id, "pause"), 403, "ACCESS_DENIED");
        assertProblem(delete(admin, id), 403, "ACCESS_DENIED");
        assertProblem(delete(admin, UUID.randomUUID()), 404, "NOT_FOUND");
    }

    @Test
    void updateChangesOnlyWhatIsGiven() throws Exception {
        UUID id = created(interval());
        Instant next = nextFireAt(id);

        JsonNode updated = body(update(asha, id, Map.of("version", 0, "name", "renamed", "misfirePolicy", "SKIP",
                "intervalSeconds", 3600, "job", job("priority", 9))));

        assertThat(updated.path("version").asInt()).isEqualTo(1);
        assertThat(updated.path("name").asString()).isEqualTo("renamed");
        assertThat(updated.path("misfirePolicy").asString()).isEqualTo("SKIP");
        assertThat(updated.path("overlapPolicy").asString()).isEqualTo("ALLOW");
        assertThat(updated.path("job").path("priority").asInt()).isEqualTo(9);
        assertThat(nextFireAt(id)).as("the trigger is the same").isEqualTo(next);
        assertThat(schedule(id)).isEqualTo(updated);
    }

    @Test
    void changingTheTriggerPlansTheNextFiringAgain() throws Exception {
        UUID id = created(interval());

        JsonNode cron = body(update(asha, id, Map.of("version", 0, "cron", "0 0 2 * * *")));
        assertThat(cron.path("intervalSeconds").isNull()).isTrue();
        assertThat(cron.path("nextFireAt").asString()).endsWith("T02:00:00Z");

        JsonNode zoned = body(update(asha, id, Map.of("version", 1, "timezone", "Asia/Kolkata")));
        assertThat(zoned.path("cron").asString()).isEqualTo("0 0 2 * * *");
        assertThat(zoned.path("nextFireAt").asString()).endsWith("T20:30:00Z");

        JsonNode interval = body(update(asha, id, Map.of("version", 2, "intervalSeconds", 60)));
        assertThat(interval.path("cron").isNull()).isTrue();
        assertThat(nextFireAt(id)).isBefore(databaseTime().plusSeconds(61));
    }

    @Test
    void rejectsInvalidUpdates() throws Exception {
        UUID id = created(interval());

        assertProblem(update(asha, id, Map.of("name", "x")), 400, "VALIDATION_FAILED");
        assertProblem(update(asha, id, Map.of("version", 0, "cron", "nonsense")), 400, "VALIDATION_FAILED");
        assertProblem(update(asha, id, Map.of("version", 0, "cron", "0 0 2 * * *", "intervalSeconds", 60)),
                400, "VALIDATION_FAILED");
        assertProblem(update(asha, id, Map.of("version", 7, "name", "x")), 409, "VERSION_CONFLICT");
        assertThat(schedule(id).path("version").asInt()).isZero();
    }

    @Test
    void onlyOneOfSeveralConcurrentUpdatesSucceeds() throws Exception {
        UUID id = created(interval());

        List<MockHttpServletResponse> responses =
                concurrently(8, () -> update(asha, id, Map.of("version", 0, "name", "renamed")));

        assertThat(responses).extracting(MockHttpServletResponse::getStatus)
                .containsOnlyOnce(200).containsOnly(200, 409);
        assertThat(schedule(id).path("version").asInt()).isEqualTo(1);
    }

    @Test
    void pausingStopsFiringAndResumingContinuesFromNow() throws Exception {
        UUID id = created(interval());
        makeDue(id, 7200);

        JsonNode paused = body(act(asha, id, "pause"));
        assertThat(paused.path("enabled").asBoolean()).isFalse();
        assertThat(paused.path("nextFireAt").isNull()).isTrue();
        poller.poll();
        assertThat(firings(id)).isEmpty();

        JsonNode resumed = body(act(asha, id, "resume"));
        assertThat(resumed.path("enabled").asBoolean()).isTrue();
        assertThat(nextFireAt(id)).isCloseTo(databaseTime().plusSeconds(3600), within(5, ChronoUnit.SECONDS));
        poller.poll();
        assertThat(firings(id)).as("missed firings are not made up for").isEmpty();
    }

    @Test
    void repeatingPauseOrResumeChangesNothing() throws Exception {
        UUID id = created(interval());
        JsonNode before = schedule(id);
        assertThat(body(act(asha, id, "resume"))).isEqualTo(before);

        JsonNode paused = body(act(asha, id, "pause"));
        assertThat(body(act(asha, id, "pause"))).isEqualTo(paused);
    }

    @Test
    void changingThePausedTriggerDoesNotResumeIt() throws Exception {
        UUID id = created(interval());
        act(asha, id, "pause");

        JsonNode updated = body(update(asha, id, Map.of("version", 1, "cron", "0 0 2 * * *")));

        assertThat(updated.path("enabled").asBoolean()).isFalse();
        assertThat(updated.path("nextFireAt").isNull()).isTrue();
        assertThat(body(act(asha, id, "resume")).path("nextFireAt").asString()).endsWith("T02:00:00Z");
    }

    @Test
    void deletingKeepsTheCreatedJobs() throws Exception {
        UUID id = created(interval());
        makeDue(id, 5);
        poller.poll();
        String jobs = "/api/v1/jobs?scheduleId=" + id;
        assertThat(body(get(jobs, asha)).path("totalItems").asInt()).isEqualTo(1);

        assertThat(delete(asha, id).getStatus()).isEqualTo(204);

        assertProblem(get(SCHEDULES + "/" + id, asha), 404, "NOT_FOUND");
        assertProblem(delete(asha, id), 404, "NOT_FOUND");
        JsonNode remaining = body(get("/api/v1/jobs", asha));
        assertThat(remaining.path("totalItems").asInt()).isEqualTo(1);
        assertThat(remaining.path("items").path(0).path("scheduleId").isNull()).isTrue();
        assertThat(create(asha, interval()).getStatus()).as("the name is free again").isEqualTo(201);
    }

    @Test
    void previewListsFiringsWithoutSaving() throws Exception {
        MockHttpServletResponse response = send(HttpMethod.POST, SCHEDULES + "/preview", asha,
                Map.of("cron", "0 0 2 * * *", "timezone", "Asia/Kolkata"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(body(response).path("fireTimes")).hasSize(5)
                .allSatisfy(time -> assertThat(time.asString()).endsWith("T20:30:00Z"));
        assertProblem(send(HttpMethod.POST, SCHEDULES + "/preview", asha, Map.of()), 400, "VALIDATION_FAILED");
        assertThat(jdbc.sql("SELECT count(*) FROM job_schedules").query(Integer.class).single()).isZero();
    }

    private static List<String> ids(JsonNode page) {
        return page.path("items").valueStream().map(item -> item.path("id").asString()).toList();
    }
}
