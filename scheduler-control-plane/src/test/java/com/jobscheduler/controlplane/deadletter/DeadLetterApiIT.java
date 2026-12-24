package com.jobscheduler.controlplane.deadletter;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

class DeadLetterApiIT extends ApiIntegrationTest {

    private static final String LETTERS = "/api/v1/dead-letters";

    private User owner;
    private User administrator;
    private String admin;

    @BeforeEach
    void createUsers() {
        owner = user("asha", Role.USER);
        administrator = user("root", Role.ADMIN);
        admin = token(administrator);
    }

    @Test
    void listsOpenOnesNewestFirstInPages() throws Exception {
        UUID first = letter(deadJob(), "ATTEMPTS_EXHAUSTED");
        UUID second = letter(deadJob(), "NON_RETRYABLE");
        UUID third = letter(null, "MALFORMED_MESSAGE");
        dismiss(letter(deadJob(), "DELIVERY_LIMIT"));

        JsonNode page = body(get(LETTERS + "?size=2", admin));

        assertThat(page.path("totalItems").asInt()).isEqualTo(3);
        assertThat(ids(page)).containsExactly(third.toString(), second.toString());
        assertThat(ids(body(get(LETTERS + "?size=2&page=1", admin)))).containsExactly(first.toString());
        assertThat(page.path("items").get(0).has("rawMessage")).as("may be large").isFalse();
    }

    @Test
    void filtersByReasonJobAndResolution() throws Exception {
        UUID job = deadJob();
        UUID exhausted = letter(job, "ATTEMPTS_EXHAUSTED");
        UUID permanent = letter(deadJob(), "NON_RETRYABLE");
        UUID dismissed = letter(deadJob(), "NON_RETRYABLE");
        dismiss(dismissed);

        assertThat(ids(body(get(LETTERS + "?reason=NON_RETRYABLE", admin)))).containsExactly(permanent.toString());
        assertThat(ids(body(get(LETTERS + "?jobId=" + job, admin)))).containsExactly(exhausted.toString());
        assertThat(ids(body(get(LETTERS + "?resolved=true", admin)))).containsExactly(dismissed.toString());
        assertThat(body(get(LETTERS + "?resolved=true&reason=ATTEMPTS_EXHAUSTED", admin)).path("totalItems").asInt())
                .isZero();
        assertProblem(get(LETTERS + "?reason=UNKNOWN", admin), 400, "BAD_REQUEST");
        assertProblem(get(LETTERS + "?size=101", admin), 400, "VALIDATION_FAILED");
    }

    @Test
    void showsTheDeadLetterWithItsJob() throws Exception {
        UUID job = deadJob();

        JsonNode letter = body(get(LETTERS + "/" + letter(job, "ATTEMPTS_EXHAUSTED"), admin));

        assertThat(letter.path("reason").asString()).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertThat(letter.path("detail").asString()).isEqualTo("it failed");
        assertThat(letter.path("attempt").asInt()).isEqualTo(3);
        assertThat(letter.path("createdAt").asString()).endsWith("Z");
        assertThat(letter.path("resolution").isNull()).isTrue();
        assertThat(letter.path("job").path("id").asString()).isEqualTo(job.toString());
        assertThat(letter.path("job").path("ownerId").asString()).isEqualTo(owner.getId().toString());
        assertThat(letter.path("job").path("status").asString()).isEqualTo("DEAD");
    }

    @Test
    void showsTheContentOfAMalformedMessage() throws Exception {
        JsonNode letter = body(get(LETTERS + "/" + letter(null, "MALFORMED_MESSAGE"), admin));

        assertThat(letter.path("rawMessage").asString()).isEqualTo("not a job");
        assertThat(letter.path("job").isNull()).isTrue();
    }

    @Test
    void requeueGrantsNewAttemptsAndKeepsTheHistory() throws Exception {
        UUID job = deadJob();
        UUID letter = letter(job, "ATTEMPTS_EXHAUSTED");
        List<Map<String, Object>> history = executions(job);

        JsonNode answer = body(requeue(letter));

        assertThat(answer.path("resolution").asString()).isEqualTo("REQUEUED");
        assertThat(answer.path("resolvedBy").asString()).isEqualTo(administrator.getId().toString());
        assertThat(answer.path("resolvedAt").asString()).endsWith("Z");
        assertThat(answer.path("job").path("status").asString()).isEqualTo("SCHEDULED");
        assertThat(row(job)).containsEntry("status", "SCHEDULED").containsEntry("attempt", 3)
                .containsEntry("attempt_limit", 6).containsEntry("dispatch_id", null)
                .containsEntry("queued_at", null).containsEntry("published_at", null)
                .containsEntry("finished_at", null);
        assertThat(jdbc.sql("SELECT next_run_at <= now() FROM jobs").query(Boolean.class).single()).isTrue();
        assertThat(history).hasSize(3);
        assertThat(executions(job)).isEqualTo(history);
        assertThat(body(get(LETTERS, admin)).path("totalItems").asInt()).isZero();
        assertThat(ids(body(get(LETTERS + "?resolved=true", admin)))).containsExactly(letter.toString());
    }

    @Test
    void jobCanDieAndBeRequeuedAgain() throws Exception {
        UUID job = deadJob();
        UUID first = letter(job, "ATTEMPTS_EXHAUSTED");
        requeue(first);
        jdbc.sql("UPDATE jobs SET status = 'DEAD', attempt = 6, dispatch_id = uuidv7()").update();
        UUID second = letter(job, "ATTEMPTS_EXHAUSTED");

        assertProblem(requeue(first), 409, "ALREADY_RESOLVED");
        assertThat(row(job)).containsEntry("status", "DEAD");
        assertThat(requeue(second).getStatus()).isEqualTo(200);
        assertThat(row(job)).containsEntry("status", "SCHEDULED").containsEntry("attempt_limit", 9);
    }

    @Test
    void dismissClosesTheDeadLetterAndLeavesTheJobDead() throws Exception {
        UUID job = deadJob();
        UUID letter = letter(job, "NON_RETRYABLE");
        Map<String, Object> before = row(job);

        JsonNode answer = body(dismiss(letter));

        assertThat(answer.path("resolution").asString()).isEqualTo("DISMISSED");
        assertThat(answer.path("resolvedBy").asString()).isEqualTo(administrator.getId().toString());
        assertThat(row(job)).isEqualTo(before);
        assertProblem(dismiss(letter), 409, "ALREADY_RESOLVED");
        assertProblem(requeue(letter), 409, "ALREADY_RESOLVED");
        assertThat(body(dismiss(letter(null, "MALFORMED_MESSAGE"))).path("resolution").asString())
                .isEqualTo("DISMISSED");
    }

    @Test
    void refusesToRequeueWhatCannotRunAgain() throws Exception {
        assertProblem(requeue(letter(null, "MALFORMED_MESSAGE")), 409, "NO_JOB");

        UUID deleted = deadJob();
        UUID ofDeleted = letter(deleted, "ATTEMPTS_EXHAUSTED");
        assertThat(delete(deleted).getStatus()).isEqualTo(204);
        assertProblem(requeue(ofDeleted), 409, "ALREADY_RESOLVED");
        assertThat(body(get(LETTERS + "/" + ofDeleted, admin)).path("resolution").asString())
                .isEqualTo("JOB_DELETED");

        UUID alive = deadJob();
        UUID ofAlive = letter(alive, "ATTEMPTS_EXHAUSTED");
        jdbc.sql("UPDATE jobs SET status = 'SUCCEEDED' WHERE id = ?").param(alive).update();
        assertProblem(requeue(ofAlive), 409, "INVALID_JOB_STATE");
        assertThat(body(get(LETTERS + "/" + ofAlive, admin)).path("resolvedAt").isNull())
                .as("nothing is changed if the job cannot be").isTrue();
    }

    @Test
    void onlyOneOfSeveralRequeuesSucceeds() throws Exception {
        UUID job = deadJob();
        UUID letter = letter(job, "ATTEMPTS_EXHAUSTED");

        List<Integer> results = concurrently(6, () -> requeue(letter).getStatus());

        assertThat(results).containsOnly(200, 409).containsOnlyOnce(200);
        assertThat(row(job)).containsEntry("status", "SCHEDULED").containsEntry("attempt_limit", 6);
    }

    @Test
    void requeueAndDeleteCannotBothSucceed() throws Exception {
        for (int i = 0; i < 15; i++) {
            UUID job = deadJob();
            UUID letter = letter(job, "ATTEMPTS_EXHAUSTED");
            AtomicInteger turn = new AtomicInteger();

            List<Integer> results = concurrently(2, () -> turn.getAndIncrement() == 0
                    ? requeue(letter).getStatus() : delete(job).getStatus());

            assertThat(results).containsOnlyOnce(409);
            boolean deleted = row(job).get("deleted_at") != null;
            assertThat(row(job)).containsEntry("status", deleted ? "DEAD" : "SCHEDULED");
            assertThat(body(get(LETTERS + "/" + letter, admin)).path("resolution").asString())
                    .isEqualTo(deleted ? "JOB_DELETED" : "REQUEUED");
        }
    }

    @Test
    void isOnlyForAdministrators() throws Exception {
        UUID job = deadJob();
        String path = LETTERS + "/" + letter(job, "ATTEMPTS_EXHAUSTED");
        String user = token(owner);
        for (String each : new String[] {LETTERS, path}) {
            assertProblem(get(each, null), 401, "AUTHENTICATION_REQUIRED");
            assertProblem(get(each, user), 403, "ACCESS_DENIED");
        }
        assertProblem(send(HttpMethod.POST, path + "/requeue", user, null), 403, "ACCESS_DENIED");
        assertProblem(send(HttpMethod.POST, path + "/dismiss", user, null), 403, "ACCESS_DENIED");
        assertThat(row(job)).containsEntry("status", "DEAD");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/requeue", "/dismiss"})
    void unknownDeadLetterIsNotFound(String action) throws Exception {
        String path = LETTERS + "/" + UUID.randomUUID() + action;
        assertProblem(action.isEmpty() ? get(path, admin) : send(HttpMethod.POST, path, admin, null),
                404, "NOT_FOUND");
    }

    private MockHttpServletResponse requeue(UUID letter) {
        return send(HttpMethod.POST, LETTERS + "/" + letter + "/requeue", admin, null);
    }

    private MockHttpServletResponse dismiss(UUID letter) {
        return send(HttpMethod.POST, LETTERS + "/" + letter + "/dismiss", admin, null);
    }

    private MockHttpServletResponse delete(UUID job) {
        return send(HttpMethod.DELETE, "/api/v1/jobs/" + job, token(owner), null);
    }

    /** A job that has used its three attempts. */
    private UUID deadJob() {
        UUID id = jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt, attempt_limit,
                                  correlation_id, dispatch_id, queued_at, published_at, started_at, finished_at)
                VALUES (uuidv7(), ?, 'job', 'SIMULATED', '{}', 'DEAD', now(), 3, 3, 'c', uuidv7(), now(), now(),
                        now(), now())
                RETURNING id""").param(owner.getId()).query(UUID.class).single();
        UUID worker = jdbc.sql("""
                INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'host', 4, 'ACTIVE')
                RETURNING id""").query(UUID.class).single();
        jdbc.sql("""
                INSERT INTO job_executions (id, job_id, attempt, worker_id, status, finished_at, error)
                SELECT uuidv7(), ?, n, ?, 'FAILED', now(), 'it failed' FROM generate_series(1, 3) n""")
                .params(id, worker).update();
        return id;
    }

    private UUID letter(UUID job, String reason) {
        return jdbc.sql("""
                INSERT INTO dead_letters (id, job_id, dispatch_id, attempt, reason, detail, raw_message)
                VALUES (uuidv7(), :job, (SELECT dispatch_id FROM jobs WHERE id = :job),
                        (SELECT attempt FROM jobs WHERE id = :job), :reason, 'it failed',
                        CASE WHEN CAST(:job AS uuid) IS NULL THEN 'not a job' END)
                RETURNING id""").param("job", job, java.sql.Types.OTHER).param("reason", reason)
                .query(UUID.class).single();
    }

    private Map<String, Object> row(UUID job) {
        return jdbc.sql("SELECT * FROM jobs WHERE id = ?").param(job).query().singleRow();
    }

    private List<Map<String, Object>> executions(UUID job) {
        return jdbc.sql("SELECT * FROM job_executions WHERE job_id = ? ORDER BY attempt").param(job)
                .query().listOfRows();
    }

    private static List<String> ids(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.path("items").forEach(item -> ids.add(item.path("id").asString()));
        return ids;
    }
}
