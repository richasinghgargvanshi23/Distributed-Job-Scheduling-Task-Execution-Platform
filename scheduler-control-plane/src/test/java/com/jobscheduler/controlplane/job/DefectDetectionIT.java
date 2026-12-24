package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

import com.jobscheduler.common.repository.JobFilter;
import com.jobscheduler.common.repository.JobRepository;
import com.jobscheduler.common.repository.NewJob;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Tests the tests: introduces a defect into the ownership or idempotency handling and requires the matching check to
 * fail with the symptom of that defect. Each check first passes without it. Requiring the symptom matters, because a
 * check would also fail if the defect merely broke the application.
 */
class DefectDetectionIT extends JobApiTest {

    /** The status that a caller sees when a forbidden operation is wrongly allowed. */
    private static final String ALLOWED = "but was: 200";

    @MockitoSpyBean
    private JobRepository jobs;

    @MockitoSpyBean
    private RequestHasher hasher;

    @Test
    void readingWithoutTheOwnerIsDetected() {
        detects(this::checkForeignJobCannotBeRead, this::ignoreOwnerWhenReading, ALLOWED);
    }

    @Test
    void readingHistoryWithoutTheOwnerIsDetected() {
        detects(this::checkForeignHistoryCannotBeRead, this::ignoreOwnerWhenReading, ALLOWED);
    }

    @Test
    void listingWithoutTheOwnerIsDetected() {
        detects(this::checkListContainsOnlyOwnJobs, () -> doAnswer(call -> {
            JobFilter filter = call.getArgument(0);
            // Has no owner, so this call does not match the stub and reaches the real method.
            return jobs.search(new JobFilter(null, filter.status(), filter.type(), filter.scheduleId(),
                    filter.includeDeleted()), call.getArgument(1), call.getArgument(2));
        }).when(jobs).search(argThat(filter -> filter != null && filter.ownerId() != null), anyInt(), anyInt()),
                "were not expected");
    }

    @Test
    void cancellingWithoutTheOwnerIsDetected() {
        detects(this::checkForeignJobCannotBeCancelled, () -> doAnswer(call ->
                jdbc.sql("UPDATE jobs SET status = 'CANCELLED' WHERE id = ?")
                        .param((UUID) call.getArgument(0)).update())
                .when(jobs).cancel(any(), any()), ALLOWED);
    }

    @Test
    void deletingWithoutTheOwnerIsDetected() {
        detects(this::checkForeignJobCannotBeDeleted, () -> doAnswer(call ->
                jdbc.sql("UPDATE jobs SET deleted_at = now(), deleted_by = ? WHERE id = ?")
                        .params((UUID) call.getArgument(1), (UUID) call.getArgument(0)).update())
                .when(jobs).softDelete(any(), any()), "but was: 204");
    }

    @Test
    void updatingWithoutTheOwnerIsDetected() {
        detects(this::checkForeignJobCannotBeUpdated,
                () -> doAnswer(call -> jobs.findById(call.getArgument(0))).when(jobs).findForUpdate(any(), any()),
                ALLOWED);
    }

    @Test
    void losingTheIdempotencyKeyIsDetected() {
        detects(this::checkConcurrentSubmissionsWithOneKeyCreateOneJob, () -> doAnswer(call -> {
            NewJob job = call.getArgument(0);
            // Has no key, so this call does not match the stub and reaches the real method.
            return jobs.insertIfAbsent(new NewJob(job.ownerId(), null, null, job.name(), job.type(),
                    job.payload(), job.priority(), job.runAt(), job.timeoutSeconds(), job.retryPolicy(),
                    null, null, null, job.correlationId()));
        }).when(jobs).insertIfAbsent(argThat(job -> job != null && job.idempotencyKey() != null)),
                "but was: 8L");
    }

    @Test
    void notComparingRepeatedRequestsIsDetected() {
        detects(this::checkReusedKeyWithDifferentContentIsRejected,
                () -> doReturn("0".repeat(64)).when(hasher).hash(any(), anyInt(), anyInt(), any()), ALLOWED);
    }

    private void ignoreOwnerWhenReading() {
        doAnswer(call -> jobs.findById(call.getArgument(0)))
                .when(jobs).findByIdAndOwnerIdAndDeletedAtIsNull(any(), any());
    }

    private void detects(ThrowingCallable check, Runnable introduceDefect, String symptom) {
        assertThatCode(check).as("without the defect").doesNotThrowAnyException();
        jdbc.sql("DELETE FROM job_executions").update();
        jdbc.sql("DELETE FROM jobs").update();
        introduceDefect.run();
        assertThatThrownBy(check).as("with the defect")
                .isInstanceOf(AssertionError.class).hasMessageContaining(symptom);
    }
}
