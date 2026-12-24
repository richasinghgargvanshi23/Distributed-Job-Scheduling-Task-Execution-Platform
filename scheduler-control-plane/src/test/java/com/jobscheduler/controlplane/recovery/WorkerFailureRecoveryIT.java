package com.jobscheduler.controlplane.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.controlplane.MessagingTest;
import com.jobscheduler.controlplane.coordination.Housekeeping;
import com.jobscheduler.controlplane.coordination.HousekeepingTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

class WorkerFailureRecoveryIT extends MessagingTest {

    private static final String RECOVERED = "jobscheduler.jobs.recovered";
    private static final String VALID = "30 seconds";
    private static final String EXPIRED = "-1 second";

    @Autowired
    private WorkerFailureRecovery recovery;

    @Autowired
    private AbandonedJobs abandonedJobs;

    @Autowired
    private RecoveryProperties properties;

    @Autowired
    private Housekeeping housekeeping;

    @Autowired
    private RedisConnectionFactory redisConnections;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PostgreSQLContainer postgres;

    private UUID workerId;

    @BeforeEach
    void createWorker() {
        workerId = worker("ACTIVE", "0 seconds");
    }

    @Test
    void jobWithAnExpiredLeaseWaitsForItsNextAttempt() {
        UUID job = runningJob(2, 3, EXPIRED, VALID);
        double before = metric(RECOVERED, "attempt", "lost");

        recovery.recover();

        assertThat(row(job)).containsEntry("status", "RETRY_WAIT").containsEntry("attempt", 2)
                .containsEntry("attempt_limit", 3).containsEntry("worker_id", null)
                .containsEntry("lease_expires_at", null).containsEntry("deadline_at", null)
                .containsEntry("finished_at", null).containsEntry("last_error", "The worker stopped responding");
        // The second pause of the policy is 2 seconds, varied by up to 20 percent.
        assertThat(jdbc.sql("SELECT extract(epoch FROM next_run_at - updated_at) FROM jobs").query(Double.class)
                .single()).isBetween(1.6, 2.4);
        assertThat(executions(job)).singleElement().satisfies(execution -> assertThat(execution)
                .containsEntry("status", "LOST").containsEntry("duration_ms", null)
                .containsEntry("error", "The worker stopped responding"));
        assertThat(executions(job).getFirst().get("finished_at")).isNotNull();
        assertThat(deadLetters(job)).isEmpty();
        assertThat(metric(RECOVERED, "attempt", "lost") - before).isEqualTo(1);
    }

    @Test
    void jobWithoutAttemptsLeftIsDead() {
        UUID job = runningJob(3, 3, EXPIRED, VALID);
        Object dispatch = row(job).get("dispatch_id");

        recovery.recover();

        assertThat(row(job)).containsEntry("status", "DEAD").containsEntry("attempt", 3);
        assertThat(row(job).get("finished_at")).isNotNull();
        assertThat(executions(job).getFirst()).containsEntry("status", "LOST");
        assertThat(deadLetters(job)).singleElement().satisfies(letter -> assertThat(letter)
                .containsEntry("reason", "ATTEMPTS_EXHAUSTED").containsEntry("attempt", 3)
                .containsEntry("dispatch_id", dispatch).containsEntry("detail", "The worker stopped responding")
                .containsEntry("resolved_at", null));
    }

    @Test
    void jobPastItsDeadlineTimesOutAlthoughItsLeaseIsRenewed() {
        UUID job = runningJob(1, 3, VALID, EXPIRED);

        recovery.recover();

        assertThat(row(job)).containsEntry("status", "RETRY_WAIT")
                .containsEntry("last_error", "The job did not end when its time was up");
        assertThat(executions(job).getFirst()).containsEntry("status", "TIMED_OUT");
    }

    @ParameterizedTest
    @CsvSource({"SUCCEEDED", "RETRY_WAIT", "CANCELLED", "DEAD", "SCHEDULED"})
    void jobsInOtherStatesAreLeftAlone(String status) {
        UUID job = runningJob(1, 3, EXPIRED, EXPIRED);
        jdbc.sql("UPDATE jobs SET status = ?, worker_id = NULL, lease_expires_at = NULL, deadline_at = NULL")
                .param(status).update();
        Map<String, Object> before = row(job);

        recovery.recover();

        assertThat(row(job)).isEqualTo(before);
    }

    @Test
    void healthyJobIsLeftAloneEvenIfItsWorkerSeemsDead() {
        jdbc.sql("UPDATE workers SET last_heartbeat_at = now() - interval '1 hour'").update();
        UUID job = runningJob(1, 3, VALID, VALID);

        recovery.recover();

        assertThat(workerStatus(workerId)).isEqualTo("DEAD");
        assertThat(row(job)).containsEntry("status", "RUNNING").containsEntry("worker_id", workerId);
    }

    /** The search and the recovery are separate steps, and the worker can renew its lease between them. */
    @Test
    void leaseRenewedAfterTheSearchProtectsTheJob() {
        UUID job = runningJob(1, 3, EXPIRED, VALID);
        assertThat(abandonedJobs.find()).containsExactly(job);
        jdbc.sql("UPDATE jobs SET lease_expires_at = now() + interval '1 minute'").update();

        assertThat(abandonedJobs.recover(job)).isEmpty();

        assertThat(row(job)).containsEntry("status", "RUNNING");
    }

    @Test
    void concurrentInstancesRecoverEachJobOnce() throws Exception {
        for (int i = 0; i < 40; i++) {
            runningJob(1, 3, EXPIRED, VALID);
            runningJob(3, 3, EXPIRED, VALID);
        }
        double before = metric(RECOVERED, "attempt", "lost");

        concurrently(4, () -> {
            recovery.recover();
            return null;
        });

        assertThat(count("status = 'RETRY_WAIT' AND attempt = 1")).isEqualTo(40);
        assertThat(count("status = 'DEAD'")).isEqualTo(40);
        assertThat(metric(RECOVERED, "attempt", "lost") - before).isEqualTo(80);
        assertThat(jdbc.sql("SELECT count(*) FROM dead_letters").query(Integer.class).single()).isEqualTo(40);
    }

    /** Nothing keeps the instances apart then, except the state in PostgreSQL. */
    @Test
    void withoutRedisConcurrentInstancesStillRecoverEachJobOnce() throws Exception {
        for (int i = 0; i < 40; i++) {
            runningJob(1, 3, EXPIRED, VALID);
            runningJob(3, 3, EXPIRED, VALID);
        }
        LettuceConnectionFactory unreachable = HousekeepingTestSupport.unreachableRedis();
        try {
            concurrently(4, () -> {
                MeterRegistry metrics = new SimpleMeterRegistry();
                WorkerFailureRecovery instance = new WorkerFailureRecovery(
                        HousekeepingTestSupport.instance(unreachable, dataSource, Duration.ofSeconds(30)),
                        new AbandonedJobs(jdbc), jdbc, properties, metrics);
                // An instance whose turn is lost continues in its next pass.
                for (int pass = 0; pass < 20; pass++) {
                    instance.recover();
                }
                return null;
            });
        } finally {
            unreachable.destroy();
        }

        assertThat(count("status = 'RETRY_WAIT' AND attempt = 1")).isEqualTo(40);
        assertThat(count("status = 'DEAD'")).isEqualTo(40);
        assertThat(jdbc.sql("SELECT count(*) FROM job_executions WHERE status = 'LOST'").query(Integer.class)
                .single()).isEqualTo(80);
        assertThat(jdbc.sql("SELECT count(*) FROM dead_letters").query(Integer.class).single()).isEqualTo(40);
    }

    /** The lock expires after the first of two jobs, and another instance begins its own pass. */
    @Test
    void instanceThatLosesItsTurnLeavesTheRemainingJobsAlone() {
        UUID first = runningJob(1, 3, "-1 minute", VALID);
        UUID second = runningJob(1, 3, EXPIRED, VALID);
        Runnable takeOver = () -> jdbc.sql("UPDATE housekeeping_turns SET turn = turn + 1").update();
        AbandonedJobs jobs = new AbandonedJobs(jdbc) {
            @Override
            Optional<Recovered> recover(UUID id) {
                Optional<Recovered> recovered = super.recover(id);
                if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                    takeOver.run();
                    return recovered;
                }
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        CompletableFuture.runAsync(takeOver).join();
                    }
                });
                return recovered;
            }
        };

        new WorkerFailureRecovery(housekeeping, jobs, jdbc, properties, new SimpleMeterRegistry()).recover();

        assertThat(row(first)).containsEntry("status", "RETRY_WAIT");
        assertThat(row(second)).containsEntry("status", "RUNNING");

        recovery.recover();
        assertThat(row(second)).as("left for the next pass").containsEntry("status", "RETRY_WAIT");
    }

    /** The row locks protect a job even if two passes overlapped. */
    @Test
    void simultaneousRecoveriesOfOneJobTakeEffectOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            UUID job = runningJob(1, 3, EXPIRED, VALID);

            var results = concurrently(4, () -> abandonedJobs.recover(job));

            assertThat(results.stream().filter(Optional::isPresent)).hasSize(1);
        }
    }

    @Test
    void recoveryReleasesTheConcurrencyKey() {
        UUID job = runningJob(1, 3, EXPIRED, VALID);
        jdbc.sql("UPDATE jobs SET concurrency_key = 'k'").update();

        recovery.recover();
        UUID next = runningJob(1, 3, VALID, VALID);
        jdbc.sql("UPDATE jobs SET concurrency_key = 'k' WHERE id = ?").param(next).update();

        assertThat(row(job)).containsEntry("status", "RETRY_WAIT");
        assertThat(row(next)).containsEntry("status", "RUNNING");
    }

    @Test
    void failureHalfwayChangesNothingAndDoesNotHoldUpOtherJobs() {
        UUID defective = runningJob(3, 3, "-1 minute", VALID);
        jdbc.sql("""
                INSERT INTO dead_letters (id, job_id, dispatch_id, reason)
                SELECT uuidv7(), id, dispatch_id, 'DELIVERY_LIMIT' FROM jobs""").update();
        UUID other = runningJob(1, 3, EXPIRED, VALID);

        recovery.recover();

        assertThat(row(defective)).containsEntry("status", "RUNNING");
        assertThat(executions(defective).getFirst()).containsEntry("status", "RUNNING");
        assertThat(row(other)).containsEntry("status", "RETRY_WAIT");
    }

    @ParameterizedTest
    @CsvSource({
        "ACTIVE,   61 seconds, DEAD",
        "DRAINING, 61 seconds, DEAD",
        "ACTIVE,   50 seconds, ACTIVE",
        "DRAINING, 50 seconds, DRAINING",
        "STOPPED,  1 hour,     STOPPED",
    })
    void workersWithoutAHeartbeatAreDead(String status, String silence, String expected) {
        UUID worker = worker(status, silence);
        double before = metric("jobscheduler.workers.died");

        recovery.recover();
        recovery.recover();

        assertThat(workerStatus(worker)).isEqualTo(expected);
        assertThat(workerStatus(workerId)).isEqualTo("ACTIVE");
        assertThat(metric("jobscheduler.workers.died") - before).isEqualTo(expected.equals("DEAD") ? 1 : 0);
    }

    @Test
    void nothingIsTakenFromWorkersShortlyAfterTheStart() {
        UUID job = runningJob(1, 3, EXPIRED, VALID);
        UUID silent = worker("ACTIVE", "1 hour");
        WorkerFailureRecovery started = withGrace(housekeeping, abandonedJobs, jdbc);

        started.recover();
        assertThat(row(job)).containsEntry("status", "RUNNING");
        assertThat(workerStatus(silent)).isEqualTo("ACTIVE");

        await().atMost(Duration.ofSeconds(10)).until(() -> {
            started.recover();
            return row(job).get("status").equals("RETRY_WAIT");
        });
        assertThat(workerStatus(silent)).isEqualTo("DEAD");
    }

    @Test
    void nothingIsTakenFromWorkersShortlyAfterADatabaseOutage() {
        UUID job = runningJob(1, 3, EXPIRED, VALID);
        DataSource database = new DriverManagerDataSource(
                postgres.getJdbcUrl() + "&socketTimeout=1&connectTimeout=1", postgres.getUsername(),
                postgres.getPassword());
        JdbcClient impatient = JdbcClient.create(database);
        WorkerFailureRecovery instance = withGrace(
                HousekeepingTestSupport.instance(redisConnections, database, Duration.ofSeconds(30)),
                new AbandonedJobs(impatient), impatient);
        // The time after the start is over.
        await().pollDelay(Duration.ofMillis(2100)).until(() -> true);

        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(postgres.getContainerId()).exec();
        try {
            instance.recover();
        } finally {
            docker.unpauseContainerCmd(postgres.getContainerId()).exec();
        }
        instance.recover();
        assertThat(row(job)).as("the worker still has time to renew its lease").containsEntry("status", "RUNNING");

        await().atMost(Duration.ofSeconds(10)).until(() -> {
            instance.recover();
            return row(job).get("status").equals("RETRY_WAIT");
        });
    }

    @Test
    void recoveryDoesNotNeedTheBroker() throws Exception {
        UUID job = runningJob(1, 3, EXPIRED, VALID);
        rabbitmqctl("stop_app");
        try {
            recovery.recover();
            assertThat(row(job)).containsEntry("status", "RETRY_WAIT");
        } finally {
            rabbitmqctl("start_app");
        }
        awaitBroker();
    }

    private WorkerFailureRecovery withGrace(Housekeeping instance, AbandonedJobs jobs, JdbcClient client) {
        MeterRegistry metrics = new SimpleMeterRegistry();
        return new WorkerFailureRecovery(instance, jobs, client, new RecoveryProperties(properties.unconfirmedAfter(),
                properties.lostAfter(), properties.abandonedAfter(), properties.workerTimeout(),
                Duration.ofSeconds(2)), metrics);
    }

    private UUID worker(String status, String silence) {
        return jdbc.sql("""
                INSERT INTO workers (id, hostname, capacity, status, last_heartbeat_at)
                VALUES (uuidv7(), 'host', 4, ?, now() - CAST(? AS interval)) RETURNING id""")
                .params(status, silence).query(UUID.class).single();
    }

    private String workerStatus(UUID id) {
        return jdbc.sql("SELECT status FROM workers WHERE id = ?").param(id).query(String.class).single();
    }

    /** A job in the state that a claim leaves behind, with its execution. */
    private UUID runningJob(int attempt, int attemptLimit, String leaseLeft, String timeLeft) {
        UUID id = jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt, attempt_limit,
                                  correlation_id, dispatch_id, queued_at, published_at, started_at, worker_id,
                                  lease_expires_at, deadline_at)
                VALUES (uuidv7(), ?, 'job', 'SIMULATED', '{}', 'RUNNING', now(), ?, ?, 'c', uuidv7(), now(), now(),
                        now(), ?, now() + CAST(? AS interval), now() + CAST(? AS interval))
                RETURNING id""")
                .params(owner.getId(), attempt, attemptLimit, workerId, leaseLeft, timeLeft)
                .query(UUID.class).single();
        jdbc.sql("""
                INSERT INTO job_executions (id, job_id, attempt, worker_id, status)
                VALUES (uuidv7(), ?, ?, ?, 'RUNNING')""").params(id, attempt, workerId).update();
        return id;
    }

    private List<Map<String, Object>> executions(UUID jobId) {
        return jdbc.sql("SELECT * FROM job_executions WHERE job_id = ?").param(jobId).query().listOfRows();
    }

    private List<Map<String, Object>> deadLetters(UUID jobId) {
        return jdbc.sql("SELECT * FROM dead_letters WHERE job_id = ?").param(jobId).query().listOfRows();
    }
}
