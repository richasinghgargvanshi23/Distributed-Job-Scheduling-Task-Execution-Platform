package com.jobscheduler.controlplane.deadletter;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.messaging.JobMessage;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Stores dead letters. Recording the same delivery again changes nothing. */
@Repository
class DeadLetterRecorder {

    private static final int MAX_RAW_MESSAGE_LENGTH = 10_000;

    private static final String MARK_DEAD = """
            UPDATE jobs
            SET status = 'DEAD',
                last_error = :detail,
                finished_at = now(),
                updated_at = now()
            WHERE id = :jobId
              AND status = 'QUEUED'
              AND dispatch_id = :dispatchId
            RETURNING attempt
            """;

    private static final String INSERT = """
            INSERT INTO dead_letters (id, job_id, dispatch_id, attempt, reason, detail)
            VALUES (uuidv7(), :jobId, :dispatchId, :attempt, :reason, :detail)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_MALFORMED = """
            INSERT INTO dead_letters (id, reason, detail, raw_message)
            VALUES (:id, 'MALFORMED_MESSAGE', :detail, :rawMessage)
            ON CONFLICT DO NOTHING
            """;

    private final JdbcClient jdbc;

    DeadLetterRecorder(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Ends a job whose message was dead-lettered before any worker claimed it. In every other case there is nothing
     * to record: a worker that ends a job records that itself, and a message from an earlier dispatch, for a
     * cancelled job or delivered twice is out of date.
     *
     * @return whether the job was ended
     */
    @Transactional
    boolean recordUnclaimed(JobMessage message, DeadLetterReason reason, String detail) {
        Optional<Integer> attempt = jdbc.sql(MARK_DEAD)
                .param("jobId", message.jobId())
                .param("dispatchId", message.dispatchId())
                .param("detail", detail)
                .query(Integer.class).optional();
        attempt.ifPresent(value -> jdbc.sql(INSERT)
                .param("jobId", message.jobId())
                .param("dispatchId", message.dispatchId())
                .param("attempt", value)
                .param("reason", reason.name())
                .param("detail", detail)
                .update());
        return attempt.isPresent();
    }

    /**
     * Without a job there is no natural key, so the ID is derived from the content. Identical messages are therefore
     * stored once.
     *
     * @return whether the message was new
     */
    @Transactional
    boolean recordMalformed(byte[] body, String detail) {
        String text = new String(body, StandardCharsets.UTF_8).replace("\0", "\uFFFD");
        return jdbc.sql(INSERT_MALFORMED)
                .param("id", UUID.nameUUIDFromBytes(body))
                .param("detail", detail)
                .param("rawMessage", text.substring(0, Math.min(text.length(), MAX_RAW_MESSAGE_LENGTH)))
                .update() == 1;
    }
}
