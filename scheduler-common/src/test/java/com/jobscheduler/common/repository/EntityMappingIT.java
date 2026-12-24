package com.jobscheduler.common.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.jobscheduler.common.domain.ExecutionStatus;
import com.jobscheduler.common.domain.Job;
import com.jobscheduler.common.domain.JobSchedule;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.common.domain.Worker;
import com.jobscheduler.common.domain.WorkerStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

class EntityMappingIT extends RepositoryTest {

    @Test
    void storesUserAndFindsItIgnoringCase() {
        User saved = user("Asha");

        User found = users.findByUsername("aSHA").orElseThrow();

        assertThat(found.getId()).isEqualTo(saved.getId());
        assertThat(found.getEmail()).isEqualTo("Asha@example.com");
        assertThat(found.getPasswordHash()).isEqualTo("hash");
        assertThat(found.getRole()).isEqualTo(Role.USER);
        assertThat(found.isEnabled()).isTrue();
        assertThat(found.getCreatedAt()).isNotNull();
    }

    @Test
    void storesWorker() {
        Worker found = workers.findById(worker().getId()).orElseThrow();

        assertThat(found.getHostname()).isEqualTo("host");
        assertThat(found.getCapacity()).isEqualTo(4);
        assertThat(found.getStatus()).isEqualTo(WorkerStatus.ACTIVE);
        assertThat(found.getStartedAt()).isNotNull();
        assertThat(found.getLastHeartbeatAt()).isNotNull();
        assertThat(found.getStoppedAt()).isNull();
    }

    @Test
    void storesCronAndIntervalSchedules() {
        UUID owner = user("owner").getId();
        Instant next = Instant.parse("2027-01-01T02:00:00Z");
        UUID cronId = schedules.save(JobSchedule.cron(owner, "nightly", "0 0 2 * * *", "Asia/Kolkata",
                "{\"type\": \"SIMULATED\"}", OverlapPolicy.SKIP, MisfirePolicy.FIRE_ONCE, next)).getId();
        UUID intervalId = schedules.save(JobSchedule.interval(owner, "often", 30, "UTC",
                "{}", OverlapPolicy.ALLOW, MisfirePolicy.SKIP, next)).getId();

        JobSchedule cron = schedules.findByIdAndOwnerId(cronId, owner).orElseThrow();
        JobSchedule interval = schedules.findById(intervalId).orElseThrow();

        assertThat(cron.getCronExpression()).isEqualTo("0 0 2 * * *");
        assertThat(cron.getIntervalSeconds()).isNull();
        assertThat(cron.getTimezone()).isEqualTo("Asia/Kolkata");
        assertThat(cron.getJobTemplate()).isEqualTo("{\"type\": \"SIMULATED\"}");
        assertThat(cron.getNextFireAt()).isEqualTo(next);
        assertThat(interval.getIntervalSeconds()).isEqualTo(30);
        assertThat(interval.getOverlapPolicy()).isEqualTo(OverlapPolicy.ALLOW);
        assertThat(interval.getMisfirePolicy()).isEqualTo(MisfirePolicy.SKIP);
        assertThat(schedules.findByIdAndOwnerId(cronId, UUID.randomUUID())).isEmpty();
    }

    @Test
    void rejectsAnEditBasedOnAStaleSchedule() {
        UUID id = schedules.save(JobSchedule.interval(user("owner").getId(), "often", 30, "UTC", "{}",
                OverlapPolicy.SKIP, MisfirePolicy.SKIP, Instant.now())).getId();
        JobSchedule first = schedules.findById(id).orElseThrow();
        JobSchedule stale = schedules.findById(id).orElseThrow();
        first.pause();
        schedules.save(first);
        stale.resume(Instant.now());

        assertThatThrownBy(() -> schedules.save(stale)).isInstanceOf(ObjectOptimisticLockingFailureException.class);

        JobSchedule stored = schedules.findById(id).orElseThrow();
        assertThat(stored.isEnabled()).isFalse();
        assertThat(stored.getVersion()).isEqualTo(1);
    }

    @Test
    void insertsJobWithDefaultsAndDatabaseTime() {
        UUID owner = user("owner").getId();

        Job job = jobs.findById(insert(newJob(owner, "key"))).orElseThrow();

        assertThat(job.getOwnerId()).isEqualTo(owner);
        assertThat(job.getType()).isEqualTo(JobType.SIMULATED);
        assertThat(job.getPayload()).isEqualTo("{\"durationMs\": 5}");
        assertThat(job.getPriority()).isEqualTo(5);
        assertThat(job.getStatus()).isEqualTo(JobStatus.SCHEDULED);
        assertThat(job.getAttempt()).isZero();
        assertThat(job.getAttemptLimit()).isEqualTo(3);
        assertThat(job.getRetryPolicy()).isEqualTo(RETRY);
        assertThat(job.getRequestHash()).isEqualTo("a".repeat(64));
        assertThat(job.getNextRunAt()).isEqualTo(job.getCreatedAt());
        assertThat(job.getVersion()).isZero();
        assertThat(job.getDeletedAt()).isNull();
    }

    @Test
    void keepsTheRequestedRunTimeAndScheduleFiring() {
        UUID owner = user("owner").getId();
        Instant planned = Instant.parse("2027-01-01T02:00:00Z");
        UUID schedule = schedules.save(JobSchedule.interval(owner, "often", 30, "UTC", "{}",
                OverlapPolicy.SKIP, MisfirePolicy.SKIP, planned)).getId();
        NewJob delayed = new NewJob(owner, null, null, "later", JobType.SIMULATED, "{}", 9,
                planned.plus(Duration.ofHours(1)), 30, RETRY, null, null, "reports", "c");

        Job later = jobs.findById(insert(delayed)).orElseThrow();
        Job fired = jobs.findById(insert(firing(owner, schedule, planned))).orElseThrow();

        assertThat(later.getNextRunAt()).isEqualTo(planned.plus(Duration.ofHours(1)));
        assertThat(later.getConcurrencyKey()).isEqualTo("reports");
        assertThat(fired.getScheduleId()).isEqualTo(schedule);
        assertThat(fired.getScheduledFor()).isEqualTo(planned);
    }

    @Test
    void readsRunningJobExecutionsAndDeadLetters() {
        UUID workerId = worker().getId();
        UUID jobId = insert(newJob(user("owner").getId(), null));
        startRunning(jobId, workerId);
        addExecution(jobId, 2, workerId);
        addExecution(jobId, 1, workerId);
        addDeadLetter(jobId);

        Job job = jobs.findById(jobId).orElseThrow();
        assertThat(job.getWorkerId()).isEqualTo(workerId);
        assertThat(job.getLeaseExpiresAt()).isBefore(job.getDeadlineAt());

        assertThat(executions.findByJobIdOrderByAttempt(jobId))
                .extracting(e -> e.getAttempt(), e -> e.getStatus(), e -> e.getDurationMs(), e -> e.getResult())
                .containsExactly(
                        tuple(1, ExecutionStatus.SUCCEEDED, 12L, "{\"ok\": true}"),
                        tuple(2, ExecutionStatus.SUCCEEDED, 12L, "{\"ok\": true}"));
        assertThat(deadLetters.findByJobIdOrderByCreatedAt(jobId)).singleElement()
                .satisfies(letter -> assertThat(letter.getDetail()).isEqualTo("failed"));
    }
}
