package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * Helpers for tests of schedules, and the checks that {@link ScheduleDefectDetectionIT} also runs against deliberately
 * broken code. Background polling is off: tests make schedules due and call the poller themselves.
 */
abstract class ScheduleTest extends ApiIntegrationTest {

    static final String SCHEDULES = "/api/v1/schedules";
    static final int INSTANCES = 4;

    @Autowired
    SchedulePoller poller;

    String asha;
    String ravi;
    String admin;

    @BeforeEach
    void createUsers() {
        User ashaUser = user("asha", Role.USER);
        asha = token(ashaUser);
        ravi = token(user("ravi", Role.USER));
        admin = token(user("root", Role.ADMIN));
    }

    static Map<String, Object> job(Object... entries) {
        return with(Map.of("type", "SIMULATED", "payload", Map.of("durationMs", 5)), entries);
    }

    /** An hourly schedule that lets jobs overlap, so that unfinished jobs do not affect a test by accident. */
    static Map<String, Object> interval(Object... entries) {
        return with(with(Map.of("name", "often", "intervalSeconds", 3600, "overlapPolicy", "ALLOW", "job", job())),
                entries);
    }

    static Map<String, Object> cron(String cron, String timezone) {
        return Map.of("name", "nightly", "cron", cron, "timezone", timezone, "job", job());
    }

    MockHttpServletResponse create(String token, Object request) {
        return send(HttpMethod.POST, SCHEDULES, token, request);
    }

    UUID created(Object request) throws Exception {
        MockHttpServletResponse response = create(asha, request);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(201);
        return UUID.fromString(body(response).path("id").asString());
    }

    MockHttpServletResponse update(String token, UUID id, Object request) {
        return send(HttpMethod.PATCH, SCHEDULES + "/" + id, token, request);
    }

    MockHttpServletResponse act(String token, UUID id, String action) {
        return send(HttpMethod.POST, SCHEDULES + "/" + id + "/" + action, token, null);
    }

    MockHttpServletResponse delete(String token, UUID id) {
        return send(HttpMethod.DELETE, SCHEDULES + "/" + id, token, null);
    }

    JsonNode schedule(UUID id) throws Exception {
        MockHttpServletResponse response = get(SCHEDULES + "/" + id, asha);
        assertThat(response.getStatus()).isEqualTo(200);
        return body(response);
    }

    Instant nextFireAt(UUID id) throws Exception {
        return Instant.parse(schedule(id).path("nextFireAt").asString());
    }

    /** Plans the next firing for the given number of seconds ago and returns that time. */
    Instant makeDue(UUID id, int secondsAgo) {
        return jdbc.sql("""
                UPDATE job_schedules SET next_fire_at = now() - make_interval(secs => ?)
                WHERE id = ? RETURNING next_fire_at""")
                .params(secondsAgo, id).query(OffsetDateTime.class).single().toInstant();
    }

    /** The planned times of the jobs that a schedule has created. */
    List<Instant> firings(UUID id) {
        return jdbc.sql("SELECT scheduled_for FROM jobs WHERE schedule_id = ? ORDER BY scheduled_for")
                .param(id).query(OffsetDateTime.class).list().stream().map(OffsetDateTime::toInstant).toList();
    }

    void setJobStatus(String status) {
        jdbc.sql("UPDATE jobs SET status = ?").param(status).update();
    }

    Instant databaseTime() {
        return jdbc.sql("SELECT now()").query(OffsetDateTime.class).single().toInstant();
    }

    /** Runs the poller of several instances at the same moment. */
    void pollConcurrently() throws Exception {
        concurrently(INSTANCES, () -> {
            poller.poll();
            return null;
        });
    }

    // Checks shared with ScheduleDefectDetectionIT.

    void checkConcurrentInstancesFireOnce() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 5);
        pollConcurrently();
        assertThat(firings(id)).containsExactly(planned);
    }

    void checkRepeatedPassesFireOnce() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 5);
        poller.poll();
        poller.poll();
        assertThat(firings(id)).containsExactly(planned);
    }

    void checkUnfinishedJobPreventsOverlap() throws Exception {
        UUID id = created(interval("overlapPolicy", "SKIP"));
        makeDue(id, 5);
        poller.poll();
        makeDue(id, 4);
        poller.poll();
        assertThat(firings(id)).hasSize(1);
    }
}
