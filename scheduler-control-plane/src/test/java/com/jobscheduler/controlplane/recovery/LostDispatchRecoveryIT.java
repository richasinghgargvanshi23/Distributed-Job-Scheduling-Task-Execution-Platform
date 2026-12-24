package com.jobscheduler.controlplane.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.JobMessageConverter;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.controlplane.MessagingTest;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

class LostDispatchRecoveryIT extends MessagingTest {

    private static final String RECOVERED = "jobscheduler.dispatch.recovered";

    @Autowired
    private LostDispatchRecovery recovery;

    @ParameterizedTest
    @CsvSource({
        // confirmed, queue empty, age, recovered
        "false, true,  25 seconds, false",
        "false, true,  31 seconds, true",
        "false, false, 31 seconds, true",
        "true,  true,  9 minutes,  false",
        "true,  true,  11 minutes, true",
        "true,  false, 11 minutes, false",
        "true,  false, 59 minutes, false",
        "true,  false, 61 minutes, true",
    })
    void recoversExactlyTheLostDispatches(boolean confirmed, boolean queueEmpty, String age, boolean recovered) {
        JobMessage job = insertQueuedJob();
        if (!confirmed) {
            jdbc.sql("UPDATE jobs SET published_at = NULL").update();
        }
        if (!queueEmpty) {
            putInQueue(new JobMessage(job.jobId(), job.dispatchId(), "c"));
        }
        ageDispatches(age);
        double before = metric(RECOVERED);

        recovery.recover();

        Map<String, Object> row = row(job.jobId());
        assertThat(row.get("status")).isEqualTo(recovered ? "SCHEDULED" : "QUEUED");
        assertThat(row.get("dispatch_id") == null).isEqualTo(recovered);
        assertThat(metric(RECOVERED) - before).isEqualTo(recovered ? 1 : 0);
    }

    @Test
    void unreachableBrokerDoesNotMeanThatItsQueueIsEmpty() throws Exception {
        JobMessage job = insertQueuedJob();
        ageDispatches("11 minutes");
        rabbitmqctl("stop_app");
        try {
            recovery.recover();
            assertThat(row(job.jobId()).get("status")).isEqualTo("QUEUED");
        } finally {
            rabbitmqctl("start_app");
        }
        awaitBroker();
    }

    @Test
    void unconfirmedDispatchesAreRecoveredWhileTheBrokerIsDown() throws Exception {
        JobMessage job = insertQueuedJob();
        jdbc.sql("UPDATE jobs SET published_at = NULL").update();
        ageDispatches("31 seconds");
        rabbitmqctl("stop_app");
        try {
            recovery.recover();
            assertThat(row(job.jobId()).get("status")).isEqualTo("SCHEDULED");
        } finally {
            rabbitmqctl("start_app");
        }
        awaitBroker();
    }

    @Test
    void keepsTheAttemptsOfARetry() {
        JobMessage job = insertQueuedJob();
        jdbc.sql("UPDATE jobs SET published_at = NULL, attempt = 2").update();
        ageDispatches("31 seconds");

        recovery.recover();

        assertThat(row(job.jobId())).containsEntry("status", "SCHEDULED").containsEntry("attempt", 2);
    }

    @Test
    void leavesOtherStatesAlone() {
        JobMessage job = insertQueuedJob();
        ageDispatches("2 hours");
        jdbc.sql("UPDATE jobs SET status = 'CANCELLED', published_at = NULL").update();

        recovery.recover();

        assertThat(row(job.jobId()).get("status")).isEqualTo("CANCELLED");
    }

    @Test
    void concurrentInstancesRecoverEachJobOnce() throws Exception {
        for (int i = 0; i < 50; i++) {
            insertQueuedJob();
        }
        ageDispatches("2 hours");
        double before = metric(RECOVERED);

        concurrently(4, () -> {
            recovery.recover();
            return null;
        });
        recovery.recover();

        assertThat(count("status = 'SCHEDULED'")).isEqualTo(50);
        assertThat(metric(RECOVERED) - before).isEqualTo(50);
    }

    private void putInQueue(JobMessage message) {
        rabbit.send(MessagingTopology.JOBS_EXCHANGE, MessagingTopology.JOBS_ROUTING_KEY,
                JobMessageConverter.toMessage(message, 5));
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                admin.getQueueInfo(MessagingTopology.JOBS_QUEUE).getMessageCount() == 1);
    }
}
