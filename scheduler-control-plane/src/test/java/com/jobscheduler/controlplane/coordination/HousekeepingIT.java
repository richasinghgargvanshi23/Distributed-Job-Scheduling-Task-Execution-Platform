package com.jobscheduler.controlplane.coordination;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/** Two instances with the real Redis and PostgreSQL. Each change adds a user, so that it can be seen. */
@ExtendWith(OutputCaptureExtension.class)
class HousekeepingIT extends ApiIntegrationTest {

    private static final String TASK = "test";
    private static final Duration LOCK_DURATION = Duration.ofMillis(1500);

    @Autowired
    private RedisConnectionFactory connections;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private HousekeepingLock lock;

    @Autowired
    private DataSource database;

    @Autowired
    @Qualifier("redis")
    private GenericContainer<?> redisContainer;

    private Housekeeping first;
    private Housekeeping second;

    @BeforeEach
    void createInstances() {
        first = HousekeepingTestSupport.instance(connections, database, LOCK_DURATION);
        second = HousekeepingTestSupport.instance(connections, database, LOCK_DURATION);
    }

    @Test
    void oneInstanceAtATimeCarriesOutATask() {
        List<String> passes = new ArrayList<>();

        first.run(TASK, turn -> {
            passes.add("first");
            second.run(TASK, other -> passes.add("second while busy"));
            second.run("other task", other -> passes.add("other task"));
        });
        second.run(TASK, turn -> passes.add("second"));

        assertThat(passes).containsExactly("first", "other task", "second");
        assertThat(redisTemplate.keys("jobscheduler:lock:*")).as("released").isEmpty();
    }

    @Test
    void lockIsReleasedWhenThePassFails() {
        assertThatThrownBy(() -> first.run(TASK, turn -> {
            throw new IllegalStateException("defect");
        })).hasMessage("defect");

        List<String> passes = new ArrayList<>();
        second.run(TASK, turn -> passes.add("second"));
        assertThat(passes).hasSize(1);
    }

    @Test
    void lockOfACrashedInstanceExpires() {
        assertThat(lock.acquire(TASK, "crashed", LOCK_DURATION)).isEqualTo(HousekeepingLock.Acquisition.ACQUIRED);
        List<String> passes = new ArrayList<>();

        second.run(TASK, turn -> passes.add("too early"));
        assertThat(passes).isEmpty();

        await().atMost(Duration.ofSeconds(5)).until(() -> {
            second.run(TASK, turn -> passes.add("after the crash"));
            return !passes.isEmpty();
        });
    }

    @Test
    void longPassKeepsTheLock() {
        List<String> passes = new ArrayList<>();

        first.run(TASK, turn -> {
            for (int i = 0; i < 10; i++) {
                pause(350);
                int number = i;
                turn.change(() -> insertUser("user" + number));
                second.run(TASK, other -> passes.add("second"));
            }
        });

        assertThat(users()).as("over twice the duration of the lock").hasSize(10);
        assertThat(passes).isEmpty();
    }

    @Test
    void holderWhoseLockExpiredChangesNothingMore() {
        List<Boolean> lost = new ArrayList<>();

        first.run(TASK, stale -> {
            stale.change(() -> insertUser("before"));
            pause(1700);
            second.run(TASK, current -> {
                assertThatThrownBy(() -> stale.change(() -> insertUser("stale")))
                        .isInstanceOf(TurnLostException.class);
                lost.add(true);
                current.change(() -> insertUser("current"));
            });
            assertThatThrownBy(() -> stale.change(() -> insertUser("stale"))).isInstanceOf(TurnLostException.class);
            lost.add(true);
        });

        assertThat(lost).hasSize(2);
        assertThat(users()).containsExactlyInAnyOrder("before", "current");
    }

    /** Neither Redis nor the clock has told the stale holder anything, so only PostgreSQL can stop it. */
    @Test
    void databaseStopsAStaleHolderThatStillTrustsItsLock() {
        Housekeeping confident = HousekeepingTestSupport.instance(connections, database, Duration.ofHours(1));

        confident.run(TASK, stale -> {
            redisTemplate.delete(HousekeepingLock.key(TASK));
            second.run(TASK, current -> current.change(() -> insertUser("current")));
            assertThatThrownBy(() -> stale.change(() -> insertUser("stale"))).isInstanceOf(TurnLostException.class);
        });

        assertThat(users()).containsExactly("current");
    }

    @Test
    void nextPassWaitsForAChangeThatIsStillInProgress() throws Exception {
        CountDownLatch changing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Void> earlier = CompletableFuture.runAsync(() -> first.run(TASK, turn -> turn.change(() -> {
            insertUser("earlier");
            changing.countDown();
            waitFor(finish);
            return null;
        })));
        assertThat(changing.await(5, TimeUnit.SECONDS)).isTrue();
        redisTemplate.delete(HousekeepingLock.key(TASK));
        List<String> seen = new ArrayList<>();

        CompletableFuture<Void> later = CompletableFuture.runAsync(() ->
                second.run(TASK, turn -> seen.addAll(turn.change(this::users))));
        pause(500);
        assertThat(later).as("waits").isNotDone();
        finish.countDown();
        CompletableFuture.allOf(earlier, later).get(10, TimeUnit.SECONDS);

        assertThat(seen).containsExactly("earlier");
    }

    @Test
    void releaseAndRenewalLeaveTheLockOfTheNextHolderAlone() {
        lock.acquire(TASK, "first", Duration.ofMillis(50));
        pause(100);
        assertThat(lock.acquire(TASK, "second", Duration.ofSeconds(30)))
                .isEqualTo(HousekeepingLock.Acquisition.ACQUIRED);

        lock.release(TASK, "first");
        assertThat(lock.renew(TASK, "first", Duration.ofHours(1))).isFalse();

        assertThat(redisTemplate.opsForValue().get(HousekeepingLock.key(TASK))).isEqualTo("second");
        assertThat(redisTemplate.getExpire(HousekeepingLock.key(TASK), TimeUnit.SECONDS)).isBetween(1L, 30L);
    }

    @Test
    void withoutRedisTheLatestPassWins() {
        LettuceConnectionFactory unreachable = HousekeepingTestSupport.unreachableRedis();
        try {
            Housekeeping isolated = HousekeepingTestSupport.instance(unreachable, database, LOCK_DURATION);
            isolated.run(TASK, turn -> {
                turn.change(() -> insertUser("isolated"));
                first.run(TASK, other -> other.change(() -> insertUser("first")));
                assertThatThrownBy(() -> turn.change(() -> insertUser("late"))).isInstanceOf(TurnLostException.class);
            });
            isolated.run(TASK, turn -> turn.change(() -> insertUser("isolated again")));
        } finally {
            unreachable.destroy();
        }
        assertThat(users()).containsExactlyInAnyOrder("isolated", "first", "isolated again");
    }

    @Test
    void housekeepingContinuesWhileRedisIsFrozenAndUsesItAgainAfterwards(CapturedOutput output) {
        var docker = DockerClientFactory.instance().client();
        first.run(TASK, turn -> turn.change(() -> insertUser("before")));
        docker.pauseContainerCmd(redisContainer.getContainerId()).exec();
        try {
            first.run(TASK, turn -> turn.change(() -> insertUser("during")));
            first.run(TASK, turn -> turn.change(() -> insertUser("during again")));
        } finally {
            docker.unpauseContainerCmd(redisContainer.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(20)).until(() -> {
            boolean[] locked = new boolean[1];
            first.run(TASK, turn -> locked[0] =
                    lock.acquire(TASK, "another", LOCK_DURATION) == HousekeepingLock.Acquisition.HELD_BY_ANOTHER);
            return locked[0];
        });

        assertThat(users()).contains("before", "during", "during again");
        assertThat(output).containsOnlyOnce("Redis is unavailable, housekeeping continues")
                .containsOnlyOnce("Redis is available again, housekeeping uses its lock");
    }

    /** Redis stores nothing permanently here, so a restart loses the lock. */
    @Test
    void passEndsWhenRedisHasLostTheLock() {
        List<String> steps = new ArrayList<>();

        first.run(TASK, turn -> {
            turn.change(() -> insertUser("before"));
            redisTemplate.delete(HousekeepingLock.key(TASK));
            pause(600);
            steps.add("renewing");
            turn.change(() -> insertUser("after"));
            steps.add("not reached");
        });

        assertThat(steps).containsExactly("renewing");
        assertThat(users()).containsExactly("before");
    }

    private int insertUser(String name) {
        return jdbc.sql("""
                INSERT INTO users (id, username, email, password_hash, role)
                VALUES (:id, :name, :name || '@example.com', 'hash', 'USER')""")
                .param("id", UUID.randomUUID()).param("name", name.replace(' ', '-')).update();
    }

    private List<String> users() {
        return jdbc.sql("SELECT replace(username, '-', ' ') FROM users").query(String.class).list();
    }

    private static void pause(long millis) {
        await().pollDelay(Duration.ofMillis(millis)).until(() -> true);
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
