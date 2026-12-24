package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * Helpers for tests of the job API, and the checks that {@link DefectDetectionIT} also runs against deliberately
 * broken code.
 */
abstract class JobApiTest extends ApiIntegrationTest {

    static final String JOBS = "/api/v1/jobs";

    User ashaUser;
    String asha;
    String ravi;
    String admin;

    @BeforeEach
    void createUsers() {
        ashaUser = user("asha", Role.USER);
        asha = token(ashaUser);
        ravi = token(user("ravi", Role.USER));
        admin = token(user("root", Role.ADMIN));
    }

    static Map<String, Object> request() {
        return with(Map.of("name", "job", "type", "SIMULATED", "payload", Map.of("durationMs", 5)));
    }

    static Map<String, Object> request(String field, Object value) {
        return with(request(), field, value);
    }

    MockHttpServletResponse submit(String token, Object request, String... headers) {
        return send(HttpMethod.POST, JOBS, token, request, headers);
    }

    String submitted(String token) throws Exception {
        MockHttpServletResponse response = submit(token, request());
        assertThat(response.getStatus()).isEqualTo(201);
        return id(response);
    }

    MockHttpServletResponse update(String token, String id, Object request) {
        return send(HttpMethod.PATCH, JOBS + "/" + id, token, request);
    }

    MockHttpServletResponse cancel(String token, String id) {
        return send(HttpMethod.POST, JOBS + "/" + id + "/cancel", token, null);
    }

    MockHttpServletResponse delete(String token, String id) {
        return send(HttpMethod.DELETE, JOBS + "/" + id, token, null);
    }

    String id(MockHttpServletResponse response) throws Exception {
        return body(response).path("id").asString();
    }

    JsonNode job(String token, String id) throws Exception {
        MockHttpServletResponse response = get(JOBS + "/" + id, token);
        assertThat(response.getStatus()).isEqualTo(200);
        return body(response);
    }

    List<String> ids(MockHttpServletResponse list) throws Exception {
        return body(list).path("items").valueStream().map(item -> item.path("id").asString()).toList();
    }

    long jobCount() {
        return jdbc.sql("SELECT count(*) FROM jobs").query(Long.class).single();
    }

    UUID worker() {
        return jdbc.sql("INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'h', 1, 'ACTIVE') "
                + "RETURNING id").query(UUID.class).single();
    }

    /** Puts a job in a state that later phases will reach by running it. */
    void setState(String id, JobStatus status) {
        String details = switch (status) {
            case QUEUED -> ", dispatch_id = uuidv7(), queued_at = now()";
            case RUNNING -> ", attempt = 1, worker_id = '" + worker()
                    + "', lease_expires_at = now(), deadline_at = now()";
            default -> "";
        };
        jdbc.sql("UPDATE jobs SET status = '" + status + "'" + details + " WHERE id = ?")
                .param(UUID.fromString(id)).update();
    }

    void addExecution(String id, int attempt, String status, String error) {
        jdbc.sql("""
                INSERT INTO job_executions (id, job_id, attempt, worker_id, status, finished_at, duration_ms, error)
                VALUES (uuidv7(), ?, ?, ?, ?, now(), 7, ?)""")
                .params(UUID.fromString(id), attempt, worker(), status, error).update();
    }

    void addDeadLetter(String id) {
        jdbc.sql("""
                INSERT INTO dead_letters (id, job_id, dispatch_id, attempt, reason)
                VALUES (uuidv7(), ?, uuidv7(), 1, 'NON_RETRYABLE')""").param(UUID.fromString(id)).update();
    }

    // Checks shared with DefectDetectionIT.

    void checkForeignJobCannotBeRead() throws Exception {
        String id = submitted(asha);
        MockHttpServletResponse foreign = get(JOBS + "/" + id, ravi);
        MockHttpServletResponse missing = get(JOBS + "/" + UUID.randomUUID(), ravi);
        assertProblem(foreign, 404, "NOT_FOUND");
        assertThat(body(foreign).path("detail")).isEqualTo(body(missing).path("detail"));
    }

    void checkForeignHistoryCannotBeRead() throws Exception {
        String id = submitted(asha);
        addExecution(id, 1, "FAILED", "private error");
        MockHttpServletResponse foreign = get(JOBS + "/" + id + "/executions", ravi);
        assertProblem(foreign, 404, "NOT_FOUND");
        assertThat(foreign.getContentAsString()).doesNotContain("private error");
    }

    void checkListContainsOnlyOwnJobs() throws Exception {
        String own = submitted(ravi);
        submitted(asha);
        MockHttpServletResponse list = get(JOBS, ravi);
        assertThat(ids(list)).containsExactly(own);
        assertThat(body(list).path("totalItems").asInt()).isEqualTo(1);
    }

    void checkForeignJobCannotBeCancelled() throws Exception {
        String id = submitted(asha);
        assertProblem(cancel(ravi, id), 404, "NOT_FOUND");
        assertThat(job(asha, id).path("status").asString()).isEqualTo("SCHEDULED");
    }

    void checkForeignJobCannotBeDeleted() throws Exception {
        String id = submitted(asha);
        setState(id, JobStatus.SUCCEEDED);
        assertProblem(delete(ravi, id), 404, "NOT_FOUND");
        assertThat(get(JOBS + "/" + id, asha).getStatus()).isEqualTo(200);
    }

    void checkForeignJobCannotBeUpdated() throws Exception {
        String id = submitted(asha);
        assertProblem(update(ravi, id, Map.of("version", 0, "name", "stolen")), 404, "NOT_FOUND");
        assertThat(job(asha, id).path("name").asString()).isEqualTo("job");
    }

    void checkConcurrentSubmissionsWithOneKeyCreateOneJob() throws Exception {
        List<MockHttpServletResponse> responses =
                concurrently(8, () -> submit(asha, request(), "Idempotency-Key", "key"));
        assertThat(jobCount()).isEqualTo(1);
        assertThat(responses).extracting(MockHttpServletResponse::getStatus)
                .containsOnlyOnce(201).containsOnly(200, 201);
        assertThat(responses).extracting(this::id).containsOnly(id(responses.getFirst()));
    }

    void checkReusedKeyWithDifferentContentIsRejected() throws Exception {
        submit(asha, request(), "Idempotency-Key", "key");
        assertProblem(submit(asha, request("priority", 9), "Idempotency-Key", "key"),
                409, "IDEMPOTENCY_KEY_REUSED");
    }
}
