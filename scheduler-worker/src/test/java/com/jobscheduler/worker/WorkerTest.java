package com.jobscheduler.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.JobMessageConverter;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.common.testsupport.PostgresTestConfiguration;
import com.jobscheduler.common.testsupport.RabbitTestConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/** A complete worker with real PostgreSQL and RabbitMQ. Tests play the part of the control plane. */
@SpringBootTest
@Import({PostgresTestConfiguration.class, RabbitTestConfiguration.class})
public abstract class WorkerTest {

    /** Runs until it is interrupted, or for a minute. */
    protected static final String LONG = "{\"durationMs\": 60000}";

    protected static final int CAPACITY = 4;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected RabbitTemplate rabbit;

    @Autowired
    protected AmqpAdmin admin;

    @Autowired
    protected MeterRegistry metrics;

    @Autowired
    protected PostgreSQLContainer postgres;

    @Autowired
    protected RabbitMQContainer broker;

    @Autowired
    protected SmartLifecycle workerLifecycle;

    protected UUID ownerId;

    @BeforeEach
    void emptyStores() {
        jdbc.sql("TRUNCATE users, workers CASCADE").update();
        ownerId = jdbc.sql("""
                INSERT INTO users (id, username, email, password_hash, role)
                VALUES (uuidv7(), 'asha', 'asha@example.com', 'hash', 'USER') RETURNING id""")
                .query(UUID.class).single();
        admin.initialize();
        admin.purgeQueue(MessagingTopology.JOBS_QUEUE);
        admin.purgeQueue(MessagingTopology.DEAD_LETTER_QUEUE);
    }

    @AfterEach
    void stopWorker() {
        if (workerLifecycle.isRunning()) {
            workerLifecycle.stop();
        }
    }

    protected JobMessage queuedJob(String payload) {
        return queuedJob("SIMULATED", payload);
    }

    /** A job in the state that a dispatch leaves behind. Its message is not sent. */
    protected JobMessage queuedJob(String type, String payload) {
        return jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt_limit,
                                  correlation_id, dispatch_id, queued_at, published_at)
                VALUES (uuidv7(), ?, 'job', ?, CAST(? AS jsonb), 'QUEUED', now(), 3, 'corr-1', uuidv7(), now(), now())
                RETURNING id AS job_id, dispatch_id, correlation_id""")
                .params(ownerId, type, payload).query(JobMessage.class).single();
    }

    /** Dispatches a job again, as the dispatcher does with one that waits for its next attempt. */
    protected JobMessage dispatchAgain(UUID jobId) {
        return jdbc.sql("""
                UPDATE jobs SET status = 'QUEUED', dispatch_id = uuidv7(), queued_at = now(), worker_id = NULL,
                    lease_expires_at = NULL, deadline_at = NULL
                WHERE id = ? RETURNING id AS job_id, dispatch_id, correlation_id""")
                .param(jobId).query(JobMessage.class).single();
    }

    protected JobMessage send(JobMessage job) {
        rabbit.send(MessagingTopology.JOBS_EXCHANGE, MessagingTopology.JOBS_ROUTING_KEY,
                JobMessageConverter.toMessage(job, 5));
        return job;
    }

    protected Map<String, Object> row(UUID jobId) {
        return jdbc.sql("SELECT * FROM jobs WHERE id = ?").param(jobId).query().singleRow();
    }

    protected String status(UUID jobId) {
        return jdbc.sql("SELECT status FROM jobs WHERE id = ?").param(jobId).query(String.class).single();
    }

    protected void set(UUID jobId, String assignments) {
        jdbc.sql("UPDATE jobs SET " + assignments + " WHERE id = ?").param(jobId).update();
    }

    protected List<Map<String, Object>> executions(UUID jobId) {
        return jdbc.sql("SELECT * FROM job_executions WHERE job_id = ? ORDER BY attempt").param(jobId)
                .query().listOfRows();
    }

    protected Map<String, Object> execution(UUID jobId) {
        assertThat(executions(jobId)).hasSize(1);
        return executions(jobId).getFirst();
    }

    protected int count(String table, String condition) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + condition).query(Integer.class).single();
    }

    protected void awaitStatus(UUID jobId, String status) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50))
                .until(() -> status(jobId).equals(status));
    }

    /** Waits until no message is ready or held by a consumer. */
    protected void awaitQueueSettled() {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(messages(MessagingTopology.JOBS_QUEUE))
                .as("messages ready and unacknowledged").isZero());
    }

    /** Counts messages that are ready and messages that are not acknowledged yet. */
    protected int messages(String queue) throws Exception {
        return rabbitmqctl("-q", "--no-table-headers", "list_queues", "name", "messages").lines()
                .filter(line -> line.startsWith(queue)).mapToInt(line -> Integer.parseInt(line.split("\\s+")[1])).sum();
    }

    protected int consumers() {
        Properties queue = admin.getQueueProperties(MessagingTopology.JOBS_QUEUE);
        return queue == null ? 0 : (int) queue.get(RabbitAdmin.QUEUE_CONSUMER_COUNT);
    }

    protected String rabbitmqctl(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("rabbitmqctl"));
        command.addAll(List.of(arguments));
        Container.ExecResult result = broker.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout();
    }

    protected void awaitBroker() {
        await().atMost(Duration.ofSeconds(60)).ignoreExceptionsInstanceOf(AmqpException.class)
                .until(() -> admin.getQueueInfo(MessagingTopology.JOBS_QUEUE) != null);
    }

    /** Stops the container from answering, without closing its connections. */
    protected static void freeze(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    protected static void unfreeze(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }

    protected double metric(String name, String... tags) {
        Counter counter = metrics.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    protected static <T> List<T> concurrently(int threads, Callable<T> action) throws Exception {
        CyclicBarrier start = new CyclicBarrier(threads);
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return action.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
