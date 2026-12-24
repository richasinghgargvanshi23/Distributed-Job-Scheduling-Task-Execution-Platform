package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.domain.RetryPolicy;
import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.common.domain.Worker;
import com.jobscheduler.common.testsupport.PostgresTestConfiguration;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Base for repository tests. Tests commit, because rolled-back tests cannot show constraint or locking behaviour
 * between transactions; the tables are emptied before each test instead.
 */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@Import(PostgresTestConfiguration.class)
abstract class RepositoryTest {

    @SpringBootApplication
    @Import(PersistenceConfiguration.class)
    static class Application {
    }

    static final RetryPolicy RETRY = new RetryPolicy(3, 1000, new BigDecimal("2.00"), 60_000);

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    UserRepository users;

    @Autowired
    WorkerRepository workers;

    @Autowired
    JobScheduleRepository schedules;

    @Autowired
    JobRepository jobs;

    @Autowired
    JobExecutionRepository executions;

    @Autowired
    DeadLetterRepository deadLetters;

    @BeforeEach
    void emptyTables() {
        jdbc.sql("TRUNCATE users, workers CASCADE").update();
    }

    User user(String name) {
        return users.save(new User(name, name + "@example.com", "hash", Role.USER));
    }

    Worker worker() {
        return workers.save(new Worker("host", 4));
    }

    static NewJob newJob(UUID ownerId, String idempotencyKey) {
        return new NewJob(ownerId, null, null, "job", JobType.SIMULATED, "{\"durationMs\": 5}", 5, null, 30, RETRY,
                idempotencyKey, idempotencyKey == null ? null : "a".repeat(64), null, "correlation");
    }

    static NewJob firing(UUID ownerId, UUID scheduleId, Instant scheduledFor) {
        return new NewJob(ownerId, scheduleId, scheduledFor, "job", JobType.SIMULATED, "{}", 5, null, 30, RETRY,
                null, null, null, "correlation");
    }

    UUID insert(NewJob job) {
        return transaction.execute(status -> jobs.insertIfAbsent(job)).orElseThrow();
    }

    void setStatus(UUID jobId, String status) {
        jdbc.sql("UPDATE jobs SET status = ? WHERE id = ?").params(status, jobId).update();
    }

    void startRunning(UUID jobId, UUID workerId) {
        jdbc.sql("""
                UPDATE jobs SET status = 'RUNNING', attempt = attempt + 1, worker_id = ?,
                    lease_expires_at = now() + interval '1 minute', deadline_at = now() + interval '2 minutes'
                WHERE id = ?""").params(workerId, jobId).update();
    }

    void addExecution(UUID jobId, int attempt, UUID workerId) {
        jdbc.sql("""
                INSERT INTO job_executions (id, job_id, attempt, worker_id, status, finished_at, duration_ms, result)
                VALUES (uuidv7(), ?, ?, ?, 'SUCCEEDED', now(), 12, '{"ok": true}')""")
                .params(jobId, attempt, workerId).update();
    }

    void addDeadLetter(UUID jobId) {
        jdbc.sql("""
                INSERT INTO dead_letters (id, job_id, dispatch_id, attempt, reason, detail)
                VALUES (uuidv7(), ?, uuidv7(), 3, 'ATTEMPTS_EXHAUSTED', 'failed')""").params(jobId).update();
    }

    /** Runs the action on several threads that start together. */
    static <T> List<T> concurrently(int threads, Callable<T> action) throws Exception {
        CyclicBarrier start = new CyclicBarrier(threads);
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}
