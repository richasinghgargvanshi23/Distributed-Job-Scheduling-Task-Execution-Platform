package com.jobscheduler.controlplane.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.controlplane.MessagingTest;
import com.jobscheduler.controlplane.recovery.LostDispatchRecovery;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

@ExtendWith(OutputCaptureExtension.class)
class DispatcherIT extends MessagingTest {

    private static final String MESSAGES = "jobscheduler.dispatch.messages";

    @Autowired
    private Dispatcher dispatcher;

    @Autowired
    private DueJobSelector selector;

    @Autowired
    private JobPublisher publisher;

    @Autowired
    private DispatchConfirmation confirmation;

    @Autowired
    private LostDispatchRecovery recovery;

    @Autowired
    private PostgreSQLContainer postgres;

    @Test
    void publishesAPersistentMessageAndRecordsItsConfirm() throws Exception {
        MockHttpServletResponse submitted = send(HttpMethod.POST, "/api/v1/jobs", token(owner), Map.of(
                "name", "job", "type", "SIMULATED", "priority", 7, "payload", Map.of("durationMs", 5)));
        UUID id = UUID.fromString(body(submitted).path("id").asString());
        double before = metric(MESSAGES, "outcome", "confirmed");

        dispatcher.poll();

        Map<String, Object> job = row(id);
        assertThat(job.get("status")).isEqualTo("QUEUED");
        assertThat(job.get("published_at")).isNotNull();
        assertThat(metric(MESSAGES, "outcome", "confirmed") - before).isEqualTo(1);
        assertThat(drain(MessagingTopology.JOBS_QUEUE)).singleElement().satisfies(message -> {
            var properties = message.getMessageProperties();
            assertThat(properties.getReceivedDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
            assertThat(properties.getPriority()).isEqualTo(7);
            assertThat(properties.getMessageId()).isEqualTo(job.get("dispatch_id").toString());
            assertThat(json.readTree(message.getBody())).as("no payload or owner").isEqualTo(json.valueToTree(Map.of(
                    "jobId", id, "dispatchId", job.get("dispatch_id"),
                    "correlationId", job.get("correlation_id"))));
        });
    }

    @Test
    void workersGetHigherPrioritiesFirstEvenIfDispatchedLater() {
        insertDueJobs(3, 2);
        dispatcher.poll();
        insertDueJobs(3, 9);
        insertDueJobs(3, 0);
        dispatcher.poll();
        insertDueJobs(3, 5);
        dispatcher.poll();

        assertThat(drain(MessagingTopology.JOBS_QUEUE))
                .extracting(message -> message.getMessageProperties().getPriority())
                .containsExactly(9, 9, 9, 5, 5, 5, 2, 2, 2, 0, 0, 0);
    }

    @Test
    void dispatchesABacklogInSeveralBatchesUpToTheLimit() {
        insertDueJobs(1100, 5);

        dispatcher.poll();

        assertThat(count("status = 'QUEUED' AND published_at IS NOT NULL")).isEqualTo(1000);
        assertThat(count("status = 'SCHEDULED'")).isEqualTo(100);
        assertThat(drainJobs()).hasSize(1000).doesNotHaveDuplicates().allMatch(this::isCurrent);
    }

    @Test
    void concurrentDispatchersPublishEveryJobOnce() throws Exception {
        insertDueJobs(700, 5);

        concurrently(4, () -> {
            dispatcher.poll();
            return null;
        });

        assertThat(count("status = 'QUEUED' AND published_at IS NOT NULL")).isEqualTo(700);
        assertThat(drainJobs()).hasSize(700).allMatch(this::isCurrent)
                .extracting(JobMessage::jobId).doesNotHaveDuplicates();
    }

    @Test
    void repeatedPassesDoNotPublishAgain() {
        insertDueJobs(5, 5);
        dispatcher.poll();
        dispatcher.poll();
        recovery.recover();
        dispatcher.poll();

        assertThat(drainJobs()).hasSize(5);
    }

    @Test
    void unroutableMessageIsNotCountedAsPublishedAndTheQueueIsRestored() {
        insertDueJobs(2, 5);
        admin.deleteQueue(MessagingTopology.JOBS_QUEUE);
        double before = metric(MESSAGES, "outcome", "unroutable");

        dispatcher.poll();

        assertThat(metric(MESSAGES, "outcome", "unroutable") - before).isEqualTo(2);
        assertThat(count("status = 'QUEUED' AND published_at IS NULL")).isEqualTo(2);
        assertThat(admin.getQueueInfo(MessagingTopology.JOBS_QUEUE)).isNotNull();
        assertEveryJobIsDeliveredAfterRecovery(2);
    }

    @Test
    void missingExchangeIsNotCountedAsPublishedAndIsRestored() {
        insertDueJobs(2, 5);
        admin.deleteExchange(MessagingTopology.JOBS_EXCHANGE);

        dispatcher.poll();

        assertThat(count("status = 'QUEUED' AND published_at IS NULL")).isEqualTo(2);
        assertEveryJobIsDeliveredAfterRecovery(2);
    }

    @Test
    void refusedMessagesAreNotCountedAsPublished() throws Exception {
        rabbitmqctl("set_policy", "full", "^jobs\\.queue$", "{\"max-length\":1}", "--apply-to", "quorum_queues");
        double before = metric(MESSAGES, "outcome", "rejected");
        try {
            // The limit takes effect with a short delay, so the first messages may still be accepted.
            await().atMost(Duration.ofSeconds(20)).pollDelay(Duration.ZERO).until(() -> {
                insertDueJobs(5, 5);
                dispatcher.poll();
                return metric(MESSAGES, "outcome", "rejected") > before;
            });
        } finally {
            rabbitmqctl("clear_policy", "full");
        }
        int refused = (int) (metric(MESSAGES, "outcome", "rejected") - before);
        assertThat(count("published_at IS NULL")).isEqualTo(refused);
        assertThat(drainJobs()).hasSize(count("published_at IS NOT NULL")).allMatch(this::isCurrent);

        jdbc.sql("DELETE FROM jobs WHERE published_at IS NOT NULL").update();
        assertEveryJobIsDeliveredAfterRecovery(refused);
    }

    @Test
    void jobsStayInTheDatabaseWhileTheBrokerIsDownAndAreDispatchedAfterwards(CapturedOutput output) throws Exception {
        insertDueJobs(3, 5);
        rabbitmqctl("stop_app");
        try {
            dispatcher.poll();
            dispatcher.poll();
            assertThat(count("status = 'SCHEDULED'")).as("still editable and cancellable").isEqualTo(3);
        } finally {
            rabbitmqctl("start_app");
        }
        awaitBroker();

        dispatcher.poll();

        assertThat(drainJobs()).hasSize(3).allMatch(this::isCurrent);
        assertThat(output.toString().split("dispatching is paused", -1)).as("reported once").hasSize(2);
        assertThat(output).contains("RabbitMQ is available again");
    }

    @Test
    void queuedMessagesSurviveABrokerRestart() throws Exception {
        insertDueJobs(3, 5);
        dispatcher.poll();

        rabbitmqctl("stop_app");
        rabbitmqctl("start_app");
        awaitBroker();

        assertThat(drainJobs()).hasSize(3).allMatch(this::isCurrent);
    }

    @Test
    void brokerThatStopsAnsweringLeavesJobsUnconfirmed() {
        insertDueJobs(3, 5);
        assertThat(publisher.isBrokerAvailable()).as("connected before the freeze").isTrue();
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(broker.getContainerId()).exec();
        try {
            long start = System.nanoTime();
            dispatcher.poll();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(30));
            assertThat(count("published_at IS NOT NULL")).isZero();
        } finally {
            docker.unpauseContainerCmd(broker.getContainerId()).exec();
        }
        awaitBroker();

        assertEveryJobIsDeliveredAfterRecovery(3);
    }

    @Test
    void dispatcherThatCrashesBeforePublishingLosesNothing() {
        insertDueJobs(3, 5);
        // All that remains of a dispatcher that dies right after its commit.
        List<SelectedJob> selected = selector.select(100, 1000);
        assertThat(selected).hasSize(3);

        dispatcher.poll();
        recovery.recover();
        dispatcher.poll();
        assertThat(drain(MessagingTopology.JOBS_QUEUE)).as("it may still be alive").isEmpty();

        assertEveryJobIsDeliveredAfterRecovery(3);
        assertThat(jdbc.sql("SELECT dispatch_id FROM jobs").query(UUID.class).list())
                .doesNotContainAnyElementsOf(selected.stream().map(SelectedJob::dispatchId).toList());
    }

    @Test
    void failureToRecordTheConfirmLeadsToASecondMessageButOnlyOneIsCurrent() {
        insertDueJobs(1, 5);
        jdbc.sql("ALTER TABLE jobs ADD CONSTRAINT injected CHECK (published_at IS NULL)").update();
        try {
            dispatcher.poll();
        } finally {
            jdbc.sql("ALTER TABLE jobs DROP CONSTRAINT injected").update();
        }
        assertThat(count("status = 'QUEUED' AND published_at IS NULL")).isEqualTo(1);

        ageDispatches("31 seconds");
        recovery.recover();
        dispatcher.poll();

        List<JobMessage> messages = drainJobs();
        assertThat(messages).hasSize(2);
        assertThat(messages.stream().filter(this::isCurrent)).as("claimable").hasSize(1);
    }

    @Test
    void failureToCommitTheSelectionPublishesNothing() {
        insertDueJobs(3, 5);
        jdbc.sql("ALTER TABLE jobs ADD CONSTRAINT injected CHECK (status <> 'QUEUED')").update();
        try {
            dispatcher.poll();
        } finally {
            jdbc.sql("ALTER TABLE jobs DROP CONSTRAINT injected").update();
        }
        assertThat(count("status = 'SCHEDULED'")).isEqualTo(3);
        assertThat(drain(MessagingTopology.JOBS_QUEUE)).isEmpty();

        dispatcher.poll();
        assertThat(drainJobs()).hasSize(3).allMatch(this::isCurrent);
    }

    @Test
    void databaseOutagePublishesNothingAndEndsByItself() {
        insertDueJobs(3, 5);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(postgres.getContainerId()).exec();
        try {
            dispatcher.poll();
            assertThat(drain(MessagingTopology.JOBS_QUEUE)).isEmpty();
        } finally {
            docker.unpauseContainerCmd(postgres.getContainerId()).exec();
        }

        // The selection may have been committed although its answer was lost, just as after a crash.
        await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until(() -> count("true") == 3);
        assertEveryJobIsDeliveredAfterRecovery(3);
    }

    @Test
    void confirmOfAJobThatWasCancelledMeanwhileChangesNothing() throws Exception {
        insertDueJobs(1, 5);
        List<SelectedJob> selected = selector.select(100, 1000);
        UUID id = selected.getFirst().id();
        assertThat(send(HttpMethod.POST, "/api/v1/jobs/" + id + "/cancel", token(owner), null).getStatus())
                .isEqualTo(200);

        confirmation.record(selected);

        assertThat(row(id).get("status")).isEqualTo("CANCELLED");
        assertThat(row(id).get("published_at")).isNull();
    }

    private void assertEveryJobIsDeliveredAfterRecovery(int jobs) {
        ageDispatches("31 seconds");
        recovery.recover();
        dispatcher.poll();
        assertThat(count("status = 'QUEUED' AND published_at IS NOT NULL")).isEqualTo(jobs);
        // Older messages may have arrived after all. They must not be claimable.
        assertThat(drainJobs().stream().filter(this::isCurrent).map(JobMessage::jobId))
                .hasSize(jobs).doesNotHaveDuplicates();
    }
}
