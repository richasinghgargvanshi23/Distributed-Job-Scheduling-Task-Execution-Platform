package com.jobscheduler.worker.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.worker.WorkerTest;
import com.jobscheduler.worker.handler.JobHandlers;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Defective handlers must neither lose a job nor block its slot. */
class UnexpectedOutcomeIT extends WorkerTest {

    @Autowired
    private JobProcessor processor;

    @Autowired
    private RunningJobs runningJobs;

    @MockitoBean
    private JobHandlers handlers;

    private UUID workerId;

    @BeforeEach
    void registerWorker() {
        workerId = jdbc.sql("""
                INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'host', 4, 'ACTIVE')
                RETURNING id""").query(UUID.class).single();
    }

    @Test
    void resultThatTheDatabaseRejectsEndsTheJob() throws Exception {
        // PostgreSQL cannot store a null character in jsonb.
        when(handlers.execute(any(), any())).thenReturn(Map.of("text", "\0"));
        JobMessage job = queuedJob(LONG);

        assertThat(processor.process(job, workerId)).isEqualTo(Handling.REJECT);

        assertThat(row(job.jobId())).containsEntry("status", "DEAD").containsEntry("result", null)
                .containsEntry("last_error", "The result could not be stored").containsEntry("worker_id", null);
        assertThat(execution(job.jobId())).containsEntry("status", "FAILED");
        assertThat(count("dead_letters", "reason = 'NON_RETRYABLE'")).isEqualTo(1);
        assertSlotIsFree();
    }

    @Test
    void unexpectedExceptionIsRepeatedWithoutRevealingItsText() throws Exception {
        when(handlers.execute(any(), any())).thenThrow(new IllegalStateException("internal detail"));
        JobMessage job = queuedJob(LONG);

        assertThat(processor.process(job, workerId)).isEqualTo(Handling.ACKNOWLEDGE);

        assertThat(row(job.jobId())).containsEntry("status", "RETRY_WAIT").containsEntry("worker_id", null)
                .containsEntry("last_error", "Unexpected IllegalStateException");
        assertThat(execution(job.jobId())).containsEntry("status", "FAILED")
                .containsEntry("error", "Unexpected IllegalStateException");
        assertThat(count("dead_letters", "true")).isZero();
        assertSlotIsFree();
    }

    private void assertSlotIsFree() {
        assertThat(runningJobs.stuck()).isZero();
        assertThat(metrics.get("jobscheduler.worker.slots.busy").gauge().value()).isZero();
    }
}
