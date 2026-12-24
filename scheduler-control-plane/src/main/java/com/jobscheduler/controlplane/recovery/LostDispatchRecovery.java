package com.jobscheduler.controlplane.recovery;

import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.controlplane.coordination.Housekeeping;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Returns QUEUED jobs to SCHEDULED when their message was never confirmed or has been lost. If the message turns up
 * after all, its dispatch ID is no longer current and it cannot start the job. One instance at a time does this.
 */
@Component
public class LostDispatchRecovery {

    private static final Logger log = LoggerFactory.getLogger(LostDispatchRecovery.class);

    private static final String RETURN_TO_SCHEDULED = """
            WITH lost AS MATERIALIZED (
                SELECT id
                FROM jobs
                WHERE status = 'QUEUED'
                  AND (published_at IS NULL AND queued_at < now() - make_interval(secs => :unconfirmedSeconds)
                       OR published_at < now() - make_interval(secs => :lostSeconds) AND :queueEmpty
                       OR published_at < now() - make_interval(secs => :abandonedSeconds))
                ORDER BY queued_at
                LIMIT 1000
                FOR UPDATE SKIP LOCKED
            )
            UPDATE jobs j
            SET status = 'SCHEDULED',
                dispatch_id = NULL,
                queued_at = NULL,
                published_at = NULL,
                updated_at = now()
            FROM lost
            WHERE j.id = lost.id
            """;

    private static final String TASK = "lost-dispatches";

    private final Housekeeping housekeeping;
    private final JdbcClient jdbc;
    private final AmqpAdmin admin;
    private final RecoveryProperties properties;
    private final Counter recoveredDispatches;

    LostDispatchRecovery(Housekeeping housekeeping, JdbcClient jdbc, AmqpAdmin admin, RecoveryProperties properties,
            MeterRegistry metrics) {
        this.housekeeping = housekeeping;
        this.jdbc = jdbc;
        this.admin = admin;
        this.properties = properties;
        this.recoveredDispatches = metrics.counter("jobscheduler.dispatch.recovered");
    }

    @Scheduled(fixedDelayString = "${jobscheduler.recovery.poll-interval}")
    public void recover() {
        try {
            housekeeping.run(TASK, this::returnLostJobs);
        } catch (RuntimeException e) {
            log.warn("Could not recover lost dispatches: {}", e.getMessage());
        }
    }

    private void returnLostJobs(Housekeeping.Turn turn) {
        // Asked before the transaction begins, because the broker may take time to answer.
        boolean queueEmpty = isQueueEmpty();
        int recovered = turn.change(() -> jdbc.sql(RETURN_TO_SCHEDULED)
                .param("unconfirmedSeconds", properties.unconfirmedAfter().toSeconds())
                .param("lostSeconds", properties.lostAfter().toSeconds())
                .param("abandonedSeconds", properties.abandonedAfter().toSeconds())
                .param("queueEmpty", queueEmpty)
                .update());
        if (recovered > 0) {
            recoveredDispatches.increment(recovered);
            log.warn("Returned {} jobs to SCHEDULED because their dispatch was unconfirmed or lost", recovered);
        }
    }

    /** An unreachable broker says nothing about its queue, so that does not count as empty. */
    private boolean isQueueEmpty() {
        try {
            QueueInformation queue = admin.getQueueInfo(MessagingTopology.JOBS_QUEUE);
            return queue != null && queue.getMessageCount() == 0;
        } catch (AmqpException e) {
            log.debug("Could not inspect the queue", e);
            return false;
        }
    }
}
