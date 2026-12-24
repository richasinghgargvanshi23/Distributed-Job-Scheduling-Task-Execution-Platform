package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

import com.jobscheduler.common.repository.JobRepository;
import com.jobscheduler.common.repository.JobScheduleRepository;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Tests the tests: introduces defects into the firing of schedules and requires the matching check to fail with the
 * symptom of that defect. Duplicates have two safeguards, the row lock and the unique constraint, so a defect in one
 * must stay harmless and a defect in both must be detected.
 */
class ScheduleDefectDetectionIT extends ScheduleTest {

    /** What the assertion reports when a second job exists for one planned time. */
    private static final String DUPLICATE = "some elements were not expected";

    @MockitoSpyBean
    private JobScheduleRepository schedules;

    @MockitoSpyBean
    private JobRepository jobs;

    @Test
    void concurrentFiringWithoutTheLockIsHarmlessWhileTheConstraintExists() {
        assertThatCode(() -> {
            fireWithoutLocking();
            checkConcurrentInstancesFireOnce();
        }).doesNotThrowAnyException();
    }

    @Test
    void theLockSufficesWithoutTheConstraint() {
        withoutConstraint(() ->
                assertThatCode(this::checkConcurrentInstancesFireOnce).doesNotThrowAnyException());
    }

    @Test
    void concurrentFiringWithoutTheLockAndTheConstraintIsDetected() {
        detects(this::checkConcurrentInstancesFireOnce, this::fireWithoutLocking, DUPLICATE);
    }

    @Test
    void notStoringTheNextTimeIsDetected() {
        detects(this::checkRepeatedPassesFireOnce,
                () -> doReturn(1).when(schedules).advance(any(), any(), anyBoolean()), DUPLICATE);
    }

    @Test
    void ignoringUnfinishedJobsIsDetected() {
        detects(this::checkUnfinishedJobPreventsOverlap,
                () -> doReturn(false).when(jobs).existsUnfinished(any()), "Expected size: 1 but was: 2");
    }

    /** Every instance reads the schedule as due before any of them changes it, which the lock would prevent. */
    private void fireWithoutLocking() {
        CyclicBarrier allHaveRead = new CyclicBarrier(INSTANCES);
        doAnswer(call -> {
            var schedule = schedules.findById((UUID) call.getArgument(0));
            allHaveRead.await(10, TimeUnit.SECONDS);
            return schedule;
        }).when(schedules).lockDue(any());
    }

    private void detects(ThrowingCallable check, Runnable introduceDefect, String symptom) {
        withoutConstraint(() -> {
            assertThatCode(check).as("without the defect").doesNotThrowAnyException();
            jdbc.sql("TRUNCATE job_schedules, jobs CASCADE").update();
            introduceDefect.run();
            assertThatThrownBy(check).as("with the defect")
                    .isInstanceOf(AssertionError.class).hasMessageContaining(symptom);
        });
    }

    private void withoutConstraint(Runnable action) {
        jdbc.sql("ALTER TABLE jobs DROP CONSTRAINT uq_jobs_schedule_firing").update();
        try {
            action.run();
        } finally {
            reset(schedules);
            reset(jobs);
            jdbc.sql("TRUNCATE jobs CASCADE").update();
            jdbc.sql("ALTER TABLE jobs ADD CONSTRAINT uq_jobs_schedule_firing UNIQUE (schedule_id, scheduled_for)")
                    .update();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM pg_constraint WHERE conname = 'uq_jobs_schedule_firing'")
                .query(Integer.class).single()).isEqualTo(1);
    }
}
