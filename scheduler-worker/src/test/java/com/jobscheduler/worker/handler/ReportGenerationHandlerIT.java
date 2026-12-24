package com.jobscheduler.worker.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.payload.ReportGenerationPayload;
import com.jobscheduler.worker.WorkerTest;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReportGenerationHandlerIT extends WorkerTest {

    private static final Instant FROM = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-02-01T00:00:00Z");

    @Autowired
    private ReportGenerationHandler handler;

    @Test
    void summarizesTheOwnersJobsOfThePeriod() {
        add("status = 'SUCCEEDED', attempt = 2, created_at = '2026-01-01T00:00:00Z'");
        add("status = 'SUCCEEDED', attempt = 1, created_at = '2026-01-31T23:59:59Z'");
        add("status = 'CANCELLED', created_at = '2026-01-10T00:00:00Z'");
        add("created_at = '2026-02-01T00:00:00Z'");
        add("created_at = '2025-12-31T23:59:59Z'");
        add("status = 'CANCELLED', created_at = '2026-01-10T00:00:00Z', deleted_at = now(), deleted_by = owner_id");
        UUID other = jdbc.sql("""
                INSERT INTO users (id, username, email, password_hash, role)
                VALUES (uuidv7(), 'ravi', 'ravi@example.com', 'hash', 'USER') RETURNING id""")
                .query(UUID.class).single();
        add("created_at = '2026-01-10T00:00:00Z', owner_id = '" + other + "'");

        ReportGenerationHandler.Result result = handler.execute(new ReportGenerationPayload(FROM, TO),
                new JobContext(UUID.randomUUID(), ownerId, 1, Duration.ofSeconds(1)));

        assertThat(result).isEqualTo(new ReportGenerationHandler.Result("csv", 2, """
                type,status,jobs,attempts
                SIMULATED,CANCELLED,1,0
                SIMULATED,SUCCEEDED,2,3
                """));
    }

    private void add(String assignments) {
        set(queuedJob("{}").jobId(), assignments);
    }
}
