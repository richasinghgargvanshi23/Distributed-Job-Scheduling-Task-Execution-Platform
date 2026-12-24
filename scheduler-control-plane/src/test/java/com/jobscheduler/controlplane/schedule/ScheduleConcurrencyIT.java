package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;

class ScheduleConcurrencyIT extends ScheduleTest {

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private ScheduleFirer firer;

    @Test
    void concurrentInstancesFireOnce() throws Exception {
        checkConcurrentInstancesFireOnce();
    }

    @Test
    void repeatedPassesFireOnce() throws Exception {
        checkRepeatedPassesFireOnce();
    }

    @Test
    void concurrentInstancesFireManySchedulesOnceEach() throws Exception {
        created(interval());
        jdbc.sql("""
                INSERT INTO job_schedules (id, owner_id, name, interval_seconds, job_template, overlap_policy,
                                           next_fire_at)
                SELECT uuidv7(), owner_id, 'copy ' || n, 60, job_template, overlap_policy, now()
                FROM job_schedules, generate_series(1, 199) n""").update();
        jdbc.sql("UPDATE job_schedules SET next_fire_at = now() - interval '1 second'").update();

        pollConcurrently();

        assertThat(jdbc.sql("SELECT count(*) FROM jobs").query(Integer.class).single()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT count(DISTINCT schedule_id) FROM jobs").query(Integer.class).single())
                .isEqualTo(200);
        assertThat(jdbc.sql("SELECT count(*) FROM job_schedules WHERE next_fire_at <= now()")
                .query(Integer.class).single()).isZero();
    }

    @Test
    void anInstanceSkipsAScheduleThatAnotherIsFiring() throws Exception {
        UUID id = created(interval());
        makeDue(id, 5);

        transaction.executeWithoutResult(status -> {
            firer.fire(id);
            // Would wait for the lock, and so time out, without SKIP LOCKED.
            assertThat(inAnotherThread(() -> {
                poller.poll();
                return true;
            })).succeedsWithin(Duration.ofSeconds(5));
        });

        assertThat(firings(id)).hasSize(1);
    }

    @Test
    void aUserChangeWaitsForAFiringInProgressAndKeepsItsResult() throws Exception {
        UUID id = created(interval());
        Instant planned = makeDue(id, 5);

        Future<MockHttpServletResponse> update = transaction.execute(status -> {
            firer.fire(id);
            Future<MockHttpServletResponse> waiting =
                    inAnotherThread(() -> update(asha, id, java.util.Map.of("version", 0, "name", "renamed")));
            await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                    .query(Integer.class).single() == 1);
            return waiting;
        });

        assertThat(update.get().getStatus()).isEqualTo(200);
        assertThat(schedule(id).path("name").asString()).isEqualTo("renamed");
        assertThat(nextFireAt(id)).isEqualTo(planned.plusSeconds(3600));
        poller.poll();
        assertThat(firings(id)).hasSize(1);
    }

    @Test
    void changesDuringFiringLeaveAConsistentState() throws Exception {
        for (int round = 0; round < 10; round++) {
            UUID id = created(interval("name", "round " + round));
            Instant planned = makeDue(id, 5);
            List<Callable<Object>> actions = List.of(
                    () -> {
                        poller.poll();
                        return null;
                    },
                    () -> act(asha, id, "pause"),
                    () -> update(asha, id, java.util.Map.of("version", 0, "misfirePolicy", "SKIP")));
            var next = actions.iterator();
            concurrently(actions.size(), () -> {
                Callable<Object> action;
                synchronized (next) {
                    action = next.next();
                }
                return action.call();
            });

            assertThat(schedule(id).path("enabled").asBoolean()).isFalse();
            assertThat(schedule(id).path("nextFireAt").isNull()).isTrue();
            assertThat(firings(id)).isSubsetOf(planned).hasSizeLessThanOrEqualTo(1);
            poller.poll();
            assertThat(firings(id)).isSubsetOf(planned).hasSizeLessThanOrEqualTo(1);
        }
    }

    private static <T> Future<T> inAnotherThread(Callable<T> action) {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(action);
        } finally {
            executor.shutdown();
        }
    }
}
