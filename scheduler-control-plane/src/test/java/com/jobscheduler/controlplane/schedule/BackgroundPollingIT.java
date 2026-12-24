package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {
    "jobscheduler.scheduling.enabled=true",
    "jobscheduler.scheduling.poll-interval=100ms"})
class BackgroundPollingIT extends ScheduleTest {

    /** The context outlives this class, and its poller would interfere with later tests. */
    @AfterAll
    static void stopPolling(@Autowired ThreadPoolTaskScheduler scheduler) {
        scheduler.shutdown();
    }

    @Test
    void firesWithoutBeingAsked() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 1);

        await().atMost(Duration.ofSeconds(10)).until(() -> !firings(id).isEmpty());
        assertThat(firings(id)).containsExactly(planned);
    }
}
