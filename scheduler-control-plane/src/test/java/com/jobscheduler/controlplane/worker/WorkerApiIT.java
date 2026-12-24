package com.jobscheduler.controlplane.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class WorkerApiIT extends ApiIntegrationTest {

    private static final String WORKERS = "/api/v1/workers";

    private User user;
    private String admin;

    @BeforeEach
    void createUsers() {
        user = user("asha", Role.USER);
        admin = token(user("root", Role.ADMIN));
    }

    @Test
    void showsStatusCapacityHeartbeatAndRunningJobs() throws Exception {
        UUID busy = worker("ACTIVE");
        worker("STOPPED");
        addRunningJob(busy);
        addRunningJob(busy);

        JsonNode worker = body(get(WORKERS + "/" + busy, admin));

        assertThat(worker.path("status").asString()).isEqualTo("ACTIVE");
        assertThat(worker.path("hostname").asString()).isEqualTo("host");
        assertThat(worker.path("capacity").asInt()).isEqualTo(4);
        assertThat(worker.path("runningJobs").asInt()).isEqualTo(2);
        assertThat(worker.path("lastHeartbeatAt").asString()).endsWith("Z");
        assertThat(worker.path("stoppedAt").isNull()).isTrue();
        assertThat(body(get(WORKERS + "?status=STOPPED", admin)).path("items").get(0).path("runningJobs").asInt())
                .isZero();
    }

    @Test
    void listsNewestFirstInPages() throws Exception {
        UUID first = worker("STOPPED");
        UUID second = worker("ACTIVE");
        UUID third = worker("ACTIVE");

        JsonNode page = body(get(WORKERS + "?size=2", admin));

        assertThat(page.path("totalItems").asInt()).isEqualTo(3);
        assertThat(page.path("items").valueStream().map(item -> item.path("id").asString()))
                .containsExactly(third.toString(), second.toString());
        assertThat(body(get(WORKERS + "?size=2&page=1", admin)).path("items").get(0).path("id").asString())
                .isEqualTo(first.toString());
        assertThat(body(get(WORKERS + "?status=ACTIVE", admin)).path("totalItems").asInt()).isEqualTo(2);
    }

    @Test
    void isOnlyForAdministrators() throws Exception {
        String path = WORKERS + "/" + worker("ACTIVE");
        for (String each : new String[] {WORKERS, path}) {
            assertProblem(get(each, null), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(get(each, token(user)), 403, "ACCESS_DENIED");
        }
        assertProblem(get(WORKERS + "/" + UUID.randomUUID(), admin), 404, "NOT_FOUND");
        assertProblem(get(WORKERS + "?status=SLEEPING", admin), 400, "BAD_REQUEST");
        assertProblem(get(WORKERS + "?size=101", admin), 400, "VALIDATION_FAILED");
    }

    private UUID worker(String status) {
        return jdbc.sql("""
                INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'host', 4, ?)
                RETURNING id""").param(status).query(UUID.class).single();
    }

    private void addRunningJob(UUID workerId) {
        jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt, attempt_limit,
                                  correlation_id, worker_id, lease_expires_at, deadline_at)
                VALUES (uuidv7(), ?, 'job', 'SIMULATED', '{}', 'RUNNING', now(), 1, 3, 'c', ?, now(), now())""")
                .params(user.getId(), workerId).update();
    }
}
