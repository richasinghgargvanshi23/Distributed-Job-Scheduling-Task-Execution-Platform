package com.jobscheduler.common.repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class JobInsertionImpl implements JobInsertion {

    private static final String INSERT = """
            INSERT INTO jobs (id, owner_id, schedule_id, scheduled_for, name, type, payload, priority, status,
                              next_run_at, timeout_seconds, max_attempts, attempt_limit, backoff_initial_ms,
                              backoff_multiplier, backoff_max_ms, idempotency_key, request_hash,
                              concurrency_key, correlation_id)
            VALUES (uuidv7(), :ownerId, CAST(:scheduleId AS uuid), CAST(:scheduledFor AS timestamptz), :name,
                    :type, CAST(:payload AS jsonb), :priority, 'SCHEDULED',
                    COALESCE(CAST(:runAt AS timestamptz), now()), :timeoutSeconds, :maxAttempts, :maxAttempts,
                    :initialDelayMs, :multiplier, :maxDelayMs, CAST(:idempotencyKey AS varchar),
                    CAST(:requestHash AS char(64)), CAST(:concurrencyKey AS varchar), :correlationId)
            ON CONFLICT DO NOTHING
            RETURNING id
            """;

    private final JdbcClient jdbc;

    JobInsertionImpl(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> insertIfAbsent(NewJob job) {
        return jdbc.sql(INSERT)
                .param("ownerId", job.ownerId())
                .param("scheduleId", job.scheduleId())
                .param("scheduledFor", utc(job.scheduledFor()))
                .param("name", job.name())
                .param("type", job.type().name())
                .param("payload", job.payload())
                .param("priority", job.priority())
                .param("runAt", utc(job.runAt()))
                .param("timeoutSeconds", job.timeoutSeconds())
                .param("maxAttempts", job.retryPolicy().maxAttempts())
                .param("initialDelayMs", job.retryPolicy().initialDelayMs())
                .param("multiplier", job.retryPolicy().multiplier())
                .param("maxDelayMs", job.retryPolicy().maxDelayMs())
                .param("idempotencyKey", job.idempotencyKey())
                .param("requestHash", job.requestHash())
                .param("concurrencyKey", job.concurrencyKey())
                .param("correlationId", job.correlationId())
                .query(UUID.class)
                .optional();
    }

    /** The PostgreSQL driver does not accept {@link Instant} parameters. */
    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
