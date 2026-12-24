package com.jobscheduler.controlplane.deadletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.JobMessageConverter;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.controlplane.MessagingTest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
    "spring.rabbitmq.listener.simple.auto-startup=true",
    "jobscheduler.dead-letters.retry-delay=50ms"})
class DeadLetterConsumerIT extends MessagingTest {

    /** The context outlives this class, and its consumer would take messages from later tests. */
    @AfterAll
    static void stopConsuming(@Autowired RabbitListenerEndpointRegistry listeners) {
        listeners.stop();
    }

    @Test
    void messageThatIsReturnedTooOftenEndsTheJob() {
        JobMessage job = insertQueuedJob();
        sendToWorkers(job);

        int deliveries = reject(MessagingTopology.JOBS_QUEUE, true, Integer.MAX_VALUE);

        assertThat(deliveries).as("the first delivery and 20 more").isEqualTo(21);
        awaitDeadLetters(1);
        assertThat(row(job.jobId())).containsEntry("status", "DEAD").containsKey("finished_at");
        assertThat(row(job.jobId()).get("finished_at")).isNotNull();
        assertThat(deadLetter()).containsEntry("job_id", job.jobId())
                .containsEntry("dispatch_id", job.dispatchId())
                .containsEntry("attempt", 0)
                .containsEntry("reason", "DELIVERY_LIMIT");
    }

    @Test
    void messageThatIsRejectedOutrightEndsTheJob() {
        JobMessage job = insertQueuedJob();
        double before = metric("jobscheduler.dead.letters", "reason", "non_retryable");
        sendToWorkers(job);

        assertThat(reject(MessagingTopology.JOBS_QUEUE, false, Integer.MAX_VALUE)).isEqualTo(1);

        awaitDeadLetters(1);
        assertThat(row(job.jobId()).get("status")).isEqualTo("DEAD");
        assertThat(deadLetter()).containsEntry("reason", "NON_RETRYABLE");
        assertThat(metric("jobscheduler.dead.letters", "reason", "non_retryable") - before).isEqualTo(1);
    }

    @Test
    void duplicateDeliveriesAreRecordedOnce() {
        JobMessage job = insertQueuedJob();
        double before = metric("jobscheduler.dead.letters", "reason", "non_retryable");
        for (int i = 0; i < 5; i++) {
            sendDead(JobMessageConverter.toMessage(job, 5));
        }

        awaitAllProcessed();

        assertThat(deadLetters()).hasSize(1);
        assertThat(metric("jobscheduler.dead.letters", "reason", "non_retryable") - before).isEqualTo(1);
    }

    @Test
    void jobThatAWorkerHasAlreadyRecordedIsLeftAlone() {
        JobMessage job = insertQueuedJob();
        jdbc.sql("UPDATE jobs SET status = 'DEAD', attempt = 3, last_error = 'boom'").update();
        jdbc.sql("""
                INSERT INTO dead_letters (id, job_id, dispatch_id, attempt, reason)
                VALUES (uuidv7(), ?, ?, 3, 'ATTEMPTS_EXHAUSTED')""")
                .params(job.jobId(), job.dispatchId()).update();
        sendDead(JobMessageConverter.toMessage(job, 5));

        awaitAllProcessed();

        assertThat(deadLetter()).containsEntry("reason", "ATTEMPTS_EXHAUSTED");
        assertThat(row(job.jobId())).containsEntry("last_error", "boom");
    }

    @Test
    void outdatedMessagesDoNotAffectTheJob() {
        JobMessage job = insertQueuedJob();
        JobMessage cancelled = insertQueuedJob();
        jdbc.sql("UPDATE jobs SET status = 'CANCELLED' WHERE id = ?").param(cancelled.jobId()).update();
        sendDead(JobMessageConverter.toMessage(new JobMessage(job.jobId(), UUID.randomUUID(), "c"), 5));
        sendDead(JobMessageConverter.toMessage(new JobMessage(UUID.randomUUID(), UUID.randomUUID(), "c"), 5));
        sendDead(JobMessageConverter.toMessage(cancelled, 5));

        awaitAllProcessed();

        assertThat(deadLetters()).isEmpty();
        assertThat(row(job.jobId()).get("status")).isEqualTo("QUEUED");
        assertThat(row(cancelled.jobId()).get("status")).isEqualTo("CANCELLED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "", "null", "[]", "{}", "{\"jobId\": \"x\", \"dispatchId\": \"y\"}",
        "{\"jobId\": \"01a2a39f-7e8a-7513-999c-e62ae034bb0f\"}", "zero \0 byte"})
    void malformedMessagesAreStoredOnceWithTheirContent(String text) {
        Message message = new Message(text.getBytes(StandardCharsets.UTF_8));
        sendDead(message);
        sendDead(message);

        awaitDeadLetters(1);
        awaitAllProcessed();

        assertThat(deadLetter()).containsEntry("reason", "MALFORMED_MESSAGE").containsEntry("job_id", null)
                .containsEntry("raw_message", text.replace('\0', '\uFFFD'));
    }

    @Test
    void hugeMalformedMessageIsShortened() {
        sendDead(new Message("x".repeat(50_000).getBytes(StandardCharsets.UTF_8)));

        awaitDeadLetters(1);

        assertThat(deadLetter().get("raw_message").toString()).hasSize(10_000);
    }

    @Test
    void failureToRecordKeepsTheMessageHoweverLongItLasts(CapturedOutput output) {
        JobMessage job = insertQueuedJob();
        // Makes the second statement of the recording fail.
        jdbc.sql("ALTER TABLE dead_letters ADD CONSTRAINT injected CHECK (reason = 'none')").update();
        try {
            sendDead(JobMessageConverter.toMessage(job, 5));
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    output.toString().split("Could not record a dead letter", -1).length > 30);
            assertThat(row(job.jobId()).get("status")).as("rolled back").isEqualTo("QUEUED");
        } finally {
            jdbc.sql("ALTER TABLE dead_letters DROP CONSTRAINT injected").update();
        }

        awaitDeadLetters(1);

        assertThat(row(job.jobId()).get("status")).isEqualTo("DEAD");
        awaitAllProcessed();
    }

    /** Without its own setting, this queue would drop a message after the default limit of 20 failed deliveries. */
    @Test
    void deadLetterQueueNeverDropsAMessage(@Autowired RabbitListenerEndpointRegistry listeners) {
        JobMessage job = insertQueuedJob();
        listeners.stop();
        try {
            sendDead(JobMessageConverter.toMessage(job, 5));
            assertThat(reject(MessagingTopology.DEAD_LETTER_QUEUE, true, 50)).isEqualTo(50);
        } finally {
            listeners.start();
        }

        awaitDeadLetters(1);

        assertThat(row(job.jobId()).get("status")).isEqualTo("DEAD");
    }

    private void sendToWorkers(JobMessage job) {
        rabbit.send(MessagingTopology.JOBS_EXCHANGE, MessagingTopology.JOBS_ROUTING_KEY,
                JobMessageConverter.toMessage(job, 5));
    }

    private void sendDead(Message message) {
        rabbit.send(MessagingTopology.DEAD_LETTER_EXCHANGE, MessagingTopology.DEAD_LETTER_ROUTING_KEY, message);
    }

    /** Rejects the only message in the queue until it is gone or the limit is reached. Returns the deliveries. */
    private int reject(String queue, boolean requeue, int limit) {
        await().atMost(Duration.ofSeconds(5)).until(() ->
                admin.getQueueInfo(queue).getMessageCount() == 1);
        return rabbit.execute(channel -> {
            int deliveries = 0;
            for (int misses = 0; misses < 10 && deliveries < limit; ) {
                var response = channel.basicGet(queue, false);
                if (response == null) {
                    misses++;
                    Thread.sleep(50);
                } else {
                    misses = 0;
                    deliveries++;
                    channel.basicReject(response.getEnvelope().getDeliveryTag(), requeue);
                }
            }
            return deliveries;
        });
    }

    private void awaitDeadLetters(int count) {
        await().atMost(Duration.ofSeconds(15)).until(() -> deadLetters().size() == count);
    }

    /** Sends a marker behind all earlier messages and waits until it has been recorded, then removes it. */
    private void awaitAllProcessed() {
        byte[] marker = ("marker " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        sendDead(new Message(marker));
        await().atMost(Duration.ofSeconds(15)).until(() ->
                jdbc.sql("DELETE FROM dead_letters WHERE id = ?").param(UUID.nameUUIDFromBytes(marker)).update() == 1);
    }

    private List<Map<String, Object>> deadLetters() {
        return jdbc.sql("SELECT * FROM dead_letters").query().listOfRows();
    }

    private Map<String, Object> deadLetter() {
        assertThat(deadLetters()).hasSize(1);
        return deadLetters().getFirst();
    }
}
