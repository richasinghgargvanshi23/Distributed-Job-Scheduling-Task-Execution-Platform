package com.jobscheduler.common.repository;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jobscheduler.common.domain.JobSchedule;
import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;

/** Each row is a statement that the named constraint must reject. */
class SchemaConstraintIT extends RepositoryTest {

    @BeforeEach
    void createRows() {
        UUID owner = user("owner").getId();
        user("other");
        UUID workerId = worker().getId();
        schedules.save(JobSchedule.interval(owner, "often", 30, "UTC", "{}",
                OverlapPolicy.SKIP, MisfirePolicy.SKIP, Instant.now()));
        UUID job = insert(newJob(owner, "key"));
        addExecution(job, 1, workerId);
        addDeadLetter(job);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            uq_users_username               | UPDATE users SET username = 'OWNER' WHERE username = 'other'
            uq_users_email                  | UPDATE users SET email = 'OWNER@example.com' WHERE username = 'other'
            users_role_check                | UPDATE users SET role = 'ROOT'
            workers_capacity_check          | UPDATE workers SET capacity = 0
            workers_status_check            | UPDATE workers SET status = 'GONE'
            uq_schedules_owner_name         | INSERT INTO job_schedules (id, owner_id, name, interval_seconds, job_template, next_fire_at) SELECT uuidv7(), owner_id, name, 60, '{}', now() FROM job_schedules
            job_schedules_interval_seconds_check | UPDATE job_schedules SET interval_seconds = 9
            ck_schedules_trigger            | UPDATE job_schedules SET cron_expression = '0 * * * * *'
            ck_schedules_next_fire          | UPDATE job_schedules SET next_fire_at = NULL
            jobs_priority_check             | UPDATE jobs SET priority = 10
            jobs_status_check               | UPDATE jobs SET status = 'UNKNOWN'
            jobs_timeout_seconds_check      | UPDATE jobs SET timeout_seconds = 901
            jobs_max_attempts_check         | UPDATE jobs SET max_attempts = 21
            jobs_backoff_multiplier_check   | UPDATE jobs SET backoff_multiplier = 0.5
            ck_jobs_backoff                 | UPDATE jobs SET backoff_max_ms = 999
            ck_jobs_attempts                | UPDATE jobs SET attempt = 4
            ck_jobs_idempotency_hash        | UPDATE jobs SET request_hash = NULL
            ck_jobs_queued                  | UPDATE jobs SET status = 'QUEUED'
            ck_jobs_running                 | UPDATE jobs SET status = 'RUNNING'
            ck_jobs_not_running             | UPDATE jobs SET worker_id = (SELECT id FROM workers)
            ck_jobs_deleted                 | UPDATE jobs SET deleted_at = now(), deleted_by = owner_id
            uq_executions_job_attempt       | INSERT INTO job_executions (id, job_id, attempt, worker_id, status) SELECT uuidv7(), job_id, attempt, worker_id, 'RUNNING' FROM job_executions
            ck_executions_finished          | UPDATE job_executions SET finished_at = NULL
            uq_dead_letters_dispatch        | INSERT INTO dead_letters (id, job_id, dispatch_id, reason) SELECT uuidv7(), job_id, dispatch_id, reason FROM dead_letters
            dead_letters_reason_check       | UPDATE dead_letters SET reason = 'OTHER'
            ck_dead_letters_resolved        | UPDATE dead_letters SET resolved_at = now()
            """)
    void rejects(String constraint, String statement) {
        assertThatThrownBy(() -> jdbc.sql(statement).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("\"" + constraint + "\"");
    }
}
