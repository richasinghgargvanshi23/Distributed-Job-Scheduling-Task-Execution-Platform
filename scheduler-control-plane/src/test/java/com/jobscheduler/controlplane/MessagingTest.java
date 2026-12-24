package com.jobscheduler.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.JobMessageConverter;
import com.jobscheduler.common.messaging.MalformedMessageException;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.common.testsupport.RabbitTestConfiguration;
import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.Container;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/** Adds a real RabbitMQ. Background work is off: tests run the dispatcher and the recovery themselves. */
@Import(RabbitTestConfiguration.class)
public abstract class MessagingTest extends ApiIntegrationTest {

    @Autowired
    protected RabbitTemplate rabbit;

    @Autowired
    protected AmqpAdmin admin;

    @Autowired
    protected RabbitMQContainer broker;

    @Autowired
    private MeterRegistry metrics;

    protected User owner;

    @BeforeEach
    void emptyQueues() {
        admin.initialize();
        admin.purgeQueue(MessagingTopology.JOBS_QUEUE);
        admin.purgeQueue(MessagingTopology.DEAD_LETTER_QUEUE);
        owner = user("asha", Role.USER);
    }

    protected void insertDueJobs(int count, int priority) {
        jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, priority, status, next_run_at, attempt_limit,
                                  correlation_id)
                SELECT uuidv7(), ?, 'job', 'SIMULATED', '{}', ?, 'SCHEDULED', now(), 3, 'c-' || n
                FROM generate_series(1, ?) n""").params(owner.getId(), priority, count).update();
    }

    /** A job in the state that a dispatch leaves behind. Its message is not sent. */
    protected JobMessage insertQueuedJob() {
        return jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt_limit,
                                  correlation_id, dispatch_id, queued_at, published_at)
                VALUES (uuidv7(), ?, 'job', 'SIMULATED', '{}', 'QUEUED', now(), 3, 'c', uuidv7(), now(), now())
                RETURNING id AS job_id, dispatch_id, correlation_id""")
                .param(owner.getId()).query(JobMessage.class).single();
    }

    protected Map<String, Object> row(UUID jobId) {
        return jdbc.sql("SELECT * FROM jobs WHERE id = ?").param(jobId).query().singleRow();
    }

    protected int count(String condition) {
        return jdbc.sql("SELECT count(*) FROM jobs WHERE " + condition).query(Integer.class).single();
    }

    /** Lets time pass for all queued jobs. */
    protected void ageDispatches(String interval) {
        jdbc.sql("UPDATE jobs SET queued_at = queued_at - CAST(:age AS interval), "
                + "published_at = published_at - CAST(:age AS interval)").param("age", interval).update();
    }

    /** Takes every message from the queue, in the order in which a worker would get them. */
    protected List<Message> drain(String queue) {
        List<Message> messages = new ArrayList<>();
        // A quorum queue can answer that it is empty shortly before a confirmed message becomes visible.
        for (int misses = 0; misses < 5; ) {
            Message message = rabbit.receive(queue);
            if (message == null) {
                misses++;
                await().pollDelay(Duration.ofMillis(100)).until(() -> true);
            } else {
                messages.add(message);
            }
        }
        return messages;
    }

    protected List<JobMessage> drainJobs() {
        return drain(MessagingTopology.JOBS_QUEUE).stream().map(MessagingTest::parse).toList();
    }

    /** Whether a worker could claim the job with this message. */
    protected boolean isCurrent(JobMessage message) {
        return jdbc.sql("SELECT count(*) FROM jobs WHERE id = ? AND dispatch_id = ? AND status = 'QUEUED'")
                .params(message.jobId(), message.dispatchId()).query(Integer.class).single() == 1;
    }

    protected double metric(String name, String... tags) {
        Counter counter = metrics.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    protected void rabbitmqctl(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("rabbitmqctl"));
        command.addAll(List.of(arguments));
        Container.ExecResult result = broker.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    protected void awaitBroker() {
        await().atMost(Duration.ofSeconds(60)).ignoreExceptionsInstanceOf(AmqpException.class).until(() ->
                admin.getQueueInfo(MessagingTopology.JOBS_QUEUE) != null
                        && Boolean.TRUE.equals(rabbit.execute(channel -> channel.isOpen())));
    }

    private static JobMessage parse(Message message) {
        try {
            return JobMessageConverter.fromMessage(message);
        } catch (MalformedMessageException e) {
            throw new AssertionError(e);
        }
    }
}
