package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.JobStatus;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

class JobChangeIT extends JobApiTest {

    private static final Set<JobStatus> EDITABLE = EnumSet.of(JobStatus.SCHEDULED, JobStatus.RETRY_WAIT);
    private static final Set<JobStatus> CANCELLABLE =
            EnumSet.of(JobStatus.SCHEDULED, JobStatus.QUEUED, JobStatus.RETRY_WAIT);
    private static final Set<JobStatus> DELETABLE =
            EnumSet.of(JobStatus.SUCCEEDED, JobStatus.DEAD, JobStatus.CANCELLED);

    @ParameterizedTest
    @EnumSource(JobStatus.class)
    void updateIsAllowedOnlyBeforeDispatch(JobStatus status) throws Exception {
        String id = submitted(asha);
        setState(id, status);

        MockHttpServletResponse response = update(asha, id, Map.of("version", 0, "priority", 9));

        if (EDITABLE.contains(status)) {
            assertThat(response.getStatus()).isEqualTo(200);
        } else {
            assertProblem(response, 409, "INVALID_JOB_STATE");
        }
        assertThat(job(asha, id).path("status").asString()).isEqualTo(status.name());
        assertThat(job(asha, id).path("priority").asInt()).isEqualTo(EDITABLE.contains(status) ? 9 : 5);
    }

    @ParameterizedTest
    @EnumSource(JobStatus.class)
    void cancelIsAllowedOnlyBeforeExecution(JobStatus status) throws Exception {
        String id = submitted(asha);
        setState(id, status);

        MockHttpServletResponse response = cancel(asha, id);

        if (CANCELLABLE.contains(status)) {
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(body(response).path("status").asString()).isEqualTo("CANCELLED");
            assertThat(body(response).path("finishedAt").isNull()).isFalse();
        } else {
            assertProblem(response, 409, "INVALID_JOB_STATE");
            assertThat(body(response).path("detail").asString()).contains(status.name());
            assertThat(job(asha, id).path("status").asString()).isEqualTo(status.name());
        }
    }

    @ParameterizedTest
    @EnumSource(JobStatus.class)
    void deleteIsAllowedOnlyAfterTheEnd(JobStatus status) throws Exception {
        String id = submitted(asha);
        setState(id, status);

        MockHttpServletResponse response = delete(asha, id);

        if (DELETABLE.contains(status)) {
            assertThat(response.getStatus()).isEqualTo(204);
            assertProblem(get(JOBS + "/" + id, asha), 404, "NOT_FOUND");
        } else {
            assertProblem(response, 409, "INVALID_JOB_STATE");
            assertThat(get(JOBS + "/" + id, asha).getStatus()).isEqualTo(200);
        }
    }

    @Test
    void updateChangesOnlyWhatIsSent() throws Exception {
        String id = submitted(asha);
        JsonNode before = job(asha, id);

        JsonNode after = body(update(asha, id, Map.of("version", 0, "name", "renamed",
                "retry", Map.of("maxAttempts", 8), "payload", Map.of("durationMs", 6))));

        assertThat(after.path("name").asString()).isEqualTo("renamed");
        assertThat(after.path("payload").path("durationMs").asInt()).isEqualTo(6);
        assertThat(after.path("retry").path("maxAttempts").asInt()).isEqualTo(8);
        assertThat(after.path("attemptLimit").asInt()).isEqualTo(8);
        assertThat(after.path("retry").path("initialDelayMs")).isEqualTo(before.path("retry").path("initialDelayMs"));
        assertThat(after.path("nextRunAt")).isEqualTo(before.path("nextRunAt"));
        assertThat(after.path("version").asInt()).isEqualTo(1);
        assertThat(job(asha, id).path("version").asInt()).isEqualTo(1);
    }

    @Test
    void updateIsValidatedLikeASubmission() throws Exception {
        String id = submitted(asha);

        assertProblem(update(asha, id, Map.of("priority", 9)), 400, "VALIDATION_FAILED");
        assertProblem(update(asha, id, Map.of("version", 0, "priority", 10)), 400, "VALIDATION_FAILED");
        assertProblem(update(asha, id, Map.of("version", 0, "name", " ")), 400, "VALIDATION_FAILED");
        assertProblem(update(asha, id, Map.of("version", 0, "payload", Map.of("records", 1))),
                400, "VALIDATION_FAILED");
        assertThat(job(asha, id).path("version").asInt()).isZero();
    }

    @Test
    void updateMustLeaveAnAttemptAndKeepsThoseGrantedByARequeue() throws Exception {
        String id = submitted(asha);
        // Three attempts were used, then a requeue granted three more, of which one is used.
        jdbc.sql("UPDATE jobs SET status = 'RETRY_WAIT', attempt = 4, attempt_limit = 6").update();

        assertProblem(update(asha, id, Map.of("version", 0, "retry", Map.of("maxAttempts", 1))),
                400, "VALIDATION_FAILED");
        JsonNode updated = body(update(asha, id, Map.of("version", 0, "retry", Map.of("maxAttempts", 5))));

        assertThat(updated.path("attemptLimit").asInt()).isEqualTo(8);
    }

    @Test
    void staleVersionIsRejected() throws Exception {
        String id = submitted(asha);
        update(asha, id, Map.of("version", 0, "name", "first"));

        assertProblem(update(asha, id, Map.of("version", 0, "name", "second")), 409, "VERSION_CONFLICT");

        assertThat(job(asha, id).path("name").asString()).isEqualTo("first");
    }

    @Test
    void onlyOneOfSeveralConcurrentUpdatesSucceeds() throws Exception {
        String id = submitted(asha);
        AtomicInteger number = new AtomicInteger();

        List<Integer> statuses = concurrently(8, () -> update(asha, id,
                Map.of("version", 0, "name", "name " + number.incrementAndGet())).getStatus());

        assertThat(statuses).containsOnlyOnce(200).containsOnly(200, 409);
        assertThat(job(asha, id).path("version").asInt()).isEqualTo(1);
    }

    @Test
    void cancelAndClaimCannotBothSucceed() throws Exception {
        UUID worker = worker();
        for (int round = 0; round < 15; round++) {
            String id = submitted(asha);
            setState(id, JobStatus.QUEUED);
            AtomicInteger turn = new AtomicInteger();

            List<Boolean> wins = concurrently(2, () -> turn.getAndIncrement() == 0
                    ? cancel(asha, id).getStatus() == 200
                    : jdbc.sql("""
                            UPDATE jobs SET status = 'RUNNING', attempt = 1, worker_id = ?, lease_expires_at = now(),
                                deadline_at = now() WHERE id = ? AND status = 'QUEUED'""")
                            .params(worker, UUID.fromString(id)).update() == 1);

            assertThat(wins).containsOnlyOnce(true).hasSize(2);
        }
    }

    @Test
    void deletionPreservesExecutionsAndDeadLetters() throws Exception {
        String id = submitted(asha);
        setState(id, JobStatus.DEAD);
        addExecution(id, 1, "FAILED", "boom");
        addDeadLetter(id);

        assertThat(delete(asha, id).getStatus()).isEqualTo(204);

        assertProblem(delete(asha, id), 404, "NOT_FOUND");
        assertProblem(cancel(asha, id), 404, "NOT_FOUND");
        assertProblem(get(JOBS + "/" + id + "/executions", asha), 404, "NOT_FOUND");
        assertThat(ids(get(JOBS, asha))).isEmpty();
        assertThat(jdbc.sql("SELECT status FROM jobs").query(String.class).single()).isEqualTo("DEAD");
        assertThat(jdbc.sql("SELECT error FROM job_executions").query(String.class).single()).isEqualTo("boom");
        assertThat(jdbc.sql("SELECT resolution FROM dead_letters").query(String.class).single())
                .isEqualTo("JOB_DELETED");
    }

    @Test
    void onlyAdministratorsReadDeletedJobs() throws Exception {
        String id = submitted(asha);
        addExecution(id, 1, "FAILED", "boom");
        cancel(asha, id);
        delete(asha, id);
        String path = JOBS + "/" + id;

        for (String url : List.of(path + "?includeDeleted=true", JOBS + "?includeDeleted=true",
                path + "/executions?includeDeleted=true")) {
            assertProblem(get(url, asha), 403, "ACCESS_DENIED");
            assertThat(get(url, admin).getStatus()).isEqualTo(200);
        }
        assertProblem(get(path, admin), 404, "NOT_FOUND");
        assertThat(ids(get(JOBS, admin))).isEmpty();
        JsonNode deleted = body(get(path + "?includeDeleted=true", admin));
        assertThat(deleted.path("deletedBy").asString()).isEqualTo(ashaUser.getId().toString());
        assertThat(deleted.path("status").asString()).isEqualTo("CANCELLED");
        assertThat(ids(get(JOBS + "?includeDeleted=true", admin))).containsExactly(id);
    }
}
