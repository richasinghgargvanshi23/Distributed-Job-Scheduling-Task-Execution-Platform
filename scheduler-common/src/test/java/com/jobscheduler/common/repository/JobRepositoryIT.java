package com.jobscheduler.common.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jobscheduler.common.domain.DeadLetterResolution;
import com.jobscheduler.common.domain.Job;
import com.jobscheduler.common.domain.JobSchedule;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.IllegalTransactionStateException;

class JobRepositoryIT extends RepositoryTest {

    @Test
    void concurrentSubmissionsWithOneKeyCreateOneJob() throws Exception {
        UUID owner = user("owner").getId();

        List<Optional<UUID>> results = concurrently(16,
                () -> transaction.execute(status -> jobs.insertIfAbsent(newJob(owner, "key"))));

        assertThat(results).filteredOn(Optional::isPresent).hasSize(1);
        assertThat(jobCount()).isEqualTo(1);
    }

    @Test
    void transactionRemainsUsableAfterAConflict() {
        UUID owner = user("owner").getId();
        UUID original = insert(newJob(owner, "key"));

        UUID found = transaction.execute(status -> {
            assertThat(jobs.insertIfAbsent(newJob(owner, "key"))).isEmpty();
            return jobs.findByOwnerIdAndIdempotencyKeyAndDeletedAtIsNull(owner, "key").orElseThrow().getId();
        });

        assertThat(found).isEqualTo(original);
    }

    @Test
    void ownersDoNotShareIdempotencyKeys() {
        insert(newJob(user("first").getId(), "key"));
        insert(newJob(user("second").getId(), "key"));

        assertThat(jobCount()).isEqualTo(2);
    }

    @Test
    void concurrentFiringsOfOneScheduleCreateOneJob() throws Exception {
        UUID owner = user("owner").getId();
        Instant planned = Instant.parse("2027-01-01T00:00:00Z");
        UUID schedule = schedules.save(JobSchedule.interval(owner, "often", 30, "UTC", "{}",
                OverlapPolicy.SKIP, MisfirePolicy.SKIP, planned)).getId();

        List<Optional<UUID>> results = concurrently(8,
                () -> transaction.execute(status -> jobs.insertIfAbsent(firing(owner, schedule, planned))));

        assertThat(results).filteredOn(Optional::isPresent).hasSize(1);
    }

    @Test
    void insertAndJpaWorkShareOneTransaction() {
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            UUID owner = users.saveAndFlush(user("temporary")).getId();
            jobs.insertIfAbsent(newJob(owner, null)).orElseThrow();
            throw new IllegalStateException("abort");
        })).hasMessage("abort");

        assertThat(users.count()).isZero();
        assertThat(jobCount()).isZero();
    }

    @Test
    void insertRequiresATransaction() {
        assertThatThrownBy(() -> jobs.insertIfAbsent(newJob(UUID.randomUUID(), null)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void lockForUpdateBlocksOtherWriters() {
        UUID owner = user("owner").getId();
        UUID id = insert(newJob(owner, null));

        transaction.executeWithoutResult(status -> {
            assertThat(jobs.findForUpdate(id, owner)).isPresent();
            assertThatThrownBy(() -> concurrently(1, () -> transaction.execute(other -> {
                jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
                return jdbc.sql("UPDATE jobs SET priority = 9 WHERE id = ?").param(id).update();
            }))).rootCause()
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState())
                            .as("lock_not_available").isEqualTo("55P03"));
        });

        assertThat(jobs.findById(id).orElseThrow().getPriority()).isEqualTo(5);
    }

    @Test
    void softDeleteHidesTheJobAndKeepsItsHistory() {
        UUID owner = user("owner").getId();
        UUID workerId = worker().getId();
        UUID id = insert(newJob(owner, "key"));
        addExecution(id, 1, workerId);
        addDeadLetter(id);
        setStatus(id, "DEAD");

        transaction.executeWithoutResult(status -> {
            assertThat(jobs.softDelete(id, owner)).isEqualTo(1);
            assertThat(deadLetters.resolveForDeletedJob(id, owner)).isEqualTo(1);
        });

        assertThat(jobs.findByIdAndOwnerIdAndDeletedAtIsNull(id, owner)).isEmpty();
        assertThat(transaction.<Optional<Job>>execute(status -> jobs.findForUpdate(id, owner))).isEmpty();
        Job kept = jobs.findById(id).orElseThrow();
        assertThat(kept.getStatus()).isEqualTo(JobStatus.DEAD);
        assertThat(kept.getDeletedBy()).isEqualTo(owner);
        assertThat(kept.getDeletedAt()).isNotNull();
        assertThat(executions.findByJobIdOrderByAttempt(id)).hasSize(1);
        assertThat(deadLetters.findByJobIdOrderByCreatedAt(id)).singleElement()
                .satisfies(letter -> assertThat(letter.getResolution()).isEqualTo(DeadLetterResolution.JOB_DELETED));
        assertThat(insert(newJob(owner, "key"))).as("the idempotency key is released").isNotEqualTo(id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SCHEDULED", "RETRY_WAIT", "RUNNING"})
    void unfinishedJobsCannotBeDeleted(String state) {
        UUID owner = user("owner").getId();
        UUID id = insert(newJob(owner, null));
        if (state.equals("RUNNING")) {
            startRunning(id, worker().getId());
        } else {
            setStatus(id, state);
        }

        assertThat(transaction.<Integer>execute(status -> jobs.softDelete(id, owner))).isZero();
        assertThat(jobs.findByIdAndOwnerIdAndDeletedAtIsNull(id, owner)).isPresent();
    }

    @Test
    void onlyOneOfSeveralConcurrentDeletesTakesEffect() throws Exception {
        UUID owner = user("owner").getId();
        UUID id = insert(newJob(owner, null));
        setStatus(id, "SUCCEEDED");

        List<Integer> updated = concurrently(8, () -> transaction.execute(status -> jobs.softDelete(id, owner)));

        assertThat(updated).containsOnlyOnce(1).hasSize(8);
        assertThat(updated.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
    }

    @Test
    void databaseRefusesToRemoveAJobWithHistory() {
        UUID id = insert(newJob(user("owner").getId(), null));
        addExecution(id, 1, worker().getId());

        assertThatThrownBy(() -> jdbc.sql("DELETE FROM jobs WHERE id = ?").param(id).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void onlyOneJobPerConcurrencyKeyCanRun() throws Exception {
        UUID owner = user("owner").getId();
        UUID workerId = worker().getId();
        for (int i = 0; i < 10; i++) {
            UUID id = insert(newJob(owner, null));
            jdbc.sql("UPDATE jobs SET concurrency_key = 'account' WHERE id = ?").param(id).update();
        }
        List<UUID> ids = jdbc.sql("SELECT id FROM jobs").query(UUID.class).list();
        var next = new ConcurrentLinkedQueue<>(ids);

        List<Boolean> started = concurrently(10, () -> {
            try {
                startRunning(next.remove(), workerId);
                return true;
            } catch (DataIntegrityViolationException keyAlreadyRunning) {
                return false;
            }
        });

        assertThat(started).filteredOn(Boolean::booleanValue).hasSize(1);
    }

    private long jobCount() {
        return jdbc.sql("SELECT count(*) FROM jobs").query(Long.class).single();
    }
}
