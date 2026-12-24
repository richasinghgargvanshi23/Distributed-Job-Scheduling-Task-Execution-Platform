package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

class ScheduleDatabaseFailureIT extends ScheduleTest {

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private TransactionTemplate transaction;

    @Test
    void failureAfterTheJobIsInsertedRollsBothBack() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 5);
        // Makes the second statement of the firing fail.
        jdbc.sql("ALTER TABLE job_schedules ADD CONSTRAINT injected CHECK (last_fired_at IS NULL)").update();
        try {
            poller.poll();
            assertThat(firings(id)).isEmpty();
            assertThat(nextFireAt(id)).as("still due").isEqualTo(planned);
        } finally {
            jdbc.sql("ALTER TABLE job_schedules DROP CONSTRAINT injected").update();
        }

        poller.poll();

        assertThat(firings(id)).containsExactly(planned);
        assertThat(nextFireAt(id)).isEqualTo(planned.plusSeconds(3600));
    }

    @Test
    void lostConnectionDuringAFiringLeavesTheScheduleDue() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 5);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> firing = transaction.execute(status -> {
                // Makes the firing wait at its insert, after it has locked the schedule.
                jdbc.sql("LOCK TABLE jobs IN SHARE MODE").update();
                Future<?> waiting = executor.submit(poller::poll);
                await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("""
                        SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity
                        WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO jobs%'""")
                        .query(Integer.class).single() == 1);
                return waiting;
            });
            firing.get();
        }
        assertThat(firings(id)).isEmpty();
        assertThat(nextFireAt(id)).isEqualTo(planned);

        poller.poll();

        assertThat(firings(id)).containsExactly(planned);
    }

    @Test
    void pollerSurvivesAnOutageAndFiresAfterwards() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 5);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(postgres.getContainerId()).exec();
        try {
            // An exception would not stop the timer, but it would be logged with a stack trace every second.
            assertThatCode(poller::poll).doesNotThrowAnyException();
        } finally {
            docker.unpauseContainerCmd(postgres.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(30)).until(() -> {
            poller.poll();
            return !firings(id).isEmpty();
        });
        poller.poll();
        assertThat(firings(id)).containsExactly(planned);
    }
}
