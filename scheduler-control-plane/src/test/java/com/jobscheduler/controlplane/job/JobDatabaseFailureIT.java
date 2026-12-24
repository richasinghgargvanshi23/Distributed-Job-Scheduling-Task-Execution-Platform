package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

class JobDatabaseFailureIT extends JobApiTest {

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private TransactionTemplate transaction;

    @Test
    void answers503WhilePostgresIsUnreachableAndRecovers() throws Exception {
        String id = submitted(asha);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(postgres.getContainerId()).exec();
        try {
            MockHttpServletResponse response = get(JOBS + "/" + id, asha);
            assertProblem(response, 503, "SERVICE_UNAVAILABLE");
            assertThat(response.getContentAsString()).doesNotContainIgnoringCase("jdbc", "postgres", "hikari");
        } finally {
            docker.unpauseContainerCmd(postgres.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(30)).until(() -> get(JOBS + "/" + id, asha).getStatus() == 200);
    }

    @Test
    void lostConnectionDuringASubmissionLeavesNothingBehindAndCanBeRepeated() throws Exception {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<MockHttpServletResponse> blocked = transaction.execute(status -> {
                // An uncommitted job with the same key makes the submission wait inside its transaction.
                jdbc.sql("""
                        INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt_limit,
                                          correlation_id, idempotency_key, request_hash)
                        VALUES (uuidv7(), ?, 'other', 'SIMULATED', '{}', 'SCHEDULED', now(), 1, 'c', 'key', 'h')""")
                        .param(ashaUser.getId()).update();
                Future<MockHttpServletResponse> submission =
                        executor.submit(() -> submit(asha, request(), "Idempotency-Key", "key"));
                await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("""
                        SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity
                        WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO jobs%'""")
                        .query(Integer.class).single() == 1);
                status.setRollbackOnly();
                return submission;
            });

            assertProblem(blocked.get(), 503, "SERVICE_UNAVAILABLE");
        }
        assertThat(jobCount()).isZero();
        assertThat(submit(asha, request(), "Idempotency-Key", "key").getStatus()).isEqualTo(201);
        assertThat(jobCount()).isEqualTo(1);
    }

    @Test
    void failureAfterTheDeletionRollsItBack() throws Exception {
        String id = submitted(asha);
        cancel(asha, id);
        addDeadLetter(id);
        // Makes the second statement of the deletion fail.
        jdbc.sql("ALTER TABLE dead_letters ADD CONSTRAINT injected CHECK (resolved_at IS NULL)").update();
        try {
            MockHttpServletResponse response = send(HttpMethod.DELETE, JOBS + "/" + id, asha, null);
            assertProblem(response, 500, "INTERNAL_ERROR");
            assertThat(response.getContentAsString()).doesNotContain("injected", "dead_letters");
        } finally {
            jdbc.sql("ALTER TABLE dead_letters DROP CONSTRAINT injected").update();
        }

        assertThat(jdbc.sql("SELECT deleted_at IS NULL FROM jobs WHERE id = ?").param(UUID.fromString(id))
                .query(Boolean.class).single()).isTrue();
        assertThat(delete(asha, id).getStatus()).isEqualTo(204);
    }
}
