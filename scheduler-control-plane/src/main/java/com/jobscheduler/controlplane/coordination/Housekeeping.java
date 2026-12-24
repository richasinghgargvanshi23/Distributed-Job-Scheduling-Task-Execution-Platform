package com.jobscheduler.controlplane.coordination;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lets one control-plane instance at a time carry out a housekeeping task. A lock in Redis decides who does. What
 * makes it safe is the turn number in PostgreSQL: every pass takes the next one, and every change checks in its own
 * transaction that no later pass has begun. An instance that was paused while its lock expired therefore changes
 * nothing. Without Redis, every instance does the work and the latest pass wins.
 */
@Component
public class Housekeeping {

    private static final Logger log = LoggerFactory.getLogger(Housekeeping.class);

    private static final String BEGIN = """
            INSERT INTO housekeeping_turns (task, turn)
            VALUES (:task, 1)
            ON CONFLICT (task) DO UPDATE
            SET turn = housekeeping_turns.turn + 1,
                started_at = now()
            RETURNING turn
            """;

    /** The shared lock makes the next pass wait until this change is committed, so the two cannot overlap. */
    private static final String CHECK = """
            SELECT turn
            FROM housekeeping_turns
            WHERE task = :task
              AND turn = :turn
            FOR SHARE
            """;

    private static final List<String> RESULTS = List.of("completed", "skipped", "lost");

    private final HousekeepingLock lock;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Duration lockDuration;
    private final MeterRegistry metrics;
    private volatile boolean withoutRedis;

    Housekeeping(HousekeepingLock lock, JdbcClient jdbc, PlatformTransactionManager transactions,
            HousekeepingProperties properties, MeterRegistry metrics) {
        this.lock = lock;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.lockDuration = properties.lockDuration();
        this.metrics = metrics;
    }

    /** One pass over a task. It ends early if another instance begins its own. */
    public final class Turn {

        private final String task;
        private final String holder;
        private final long number;
        private long renewedAt = System.nanoTime();

        private Turn(String task, String holder, long number) {
            this.task = task;
            this.holder = holder;
            this.number = number;
        }

        /**
         * Makes a change in a transaction of its own.
         *
         * @throws TurnLostException if another instance has taken over; nothing has been changed then
         */
        public <T> T change(Supplier<T> change) {
            if (System.nanoTime() - renewedAt > lockDuration.toNanos() / 3) {
                if (!lock.renew(task, holder, lockDuration)) {
                    throw new TurnLostException(task);
                }
                renewedAt = System.nanoTime();
            }
            return transaction.execute(status -> {
                if (jdbc.sql(CHECK).param("task", task).param("turn", number).query(Long.class).optional().isEmpty()) {
                    throw new TurnLostException(task);
                }
                return change.get();
            });
        }
    }

    /** Runs a pass, unless another instance is busy with the same task. */
    public void run(String task, Consumer<Turn> work) {
        // Counting nothing at first makes the series exist before their first event, which rate() would miss.
        for (String result : RESULTS) {
            passes(task, result);
        }
        String holder = UUID.randomUUID().toString();
        HousekeepingLock.Acquisition acquisition = lock.acquire(task, holder, lockDuration);
        reportRedis(acquisition != HousekeepingLock.Acquisition.REDIS_UNAVAILABLE);
        if (acquisition == HousekeepingLock.Acquisition.HELD_BY_ANOTHER) {
            passes(task, "skipped").increment();
            return;
        }
        try {
            work.accept(new Turn(task, holder, begin(task)));
            passes(task, "completed").increment();
        } catch (TurnLostException e) {
            passes(task, "lost").increment();
            log.warn("{}, so this pass ends", e.getMessage());
        } finally {
            lock.release(task, holder);
        }
    }

    private long begin(String task) {
        return transaction.execute(status -> jdbc.sql(BEGIN).param("task", task).query(Long.class).single());
    }

    private void reportRedis(boolean available) {
        if (available == withoutRedis) {
            withoutRedis = !available;
            if (withoutRedis) {
                log.warn("Redis is unavailable, housekeeping continues without its lock");
            } else {
                log.info("Redis is available again, housekeeping uses its lock");
            }
        }
    }

    private Counter passes(String task, String result) {
        return metrics.counter("jobscheduler.housekeeping.passes", "task", task, "result", result);
    }
}
