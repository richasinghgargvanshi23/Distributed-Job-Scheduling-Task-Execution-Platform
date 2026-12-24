package com.jobscheduler.controlplane.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

/** At most one job of each concurrency key is on its way to the workers. */
class ConcurrencyKeyDispatchIT extends ApiIntegrationTest {

    private static final int ALL = 1000;

    @Autowired
    private DueJobSelector selector;

    private User owner;
    private UUID worker;

    @BeforeEach
    void createOwner() {
        owner = user("asha", Role.USER);
        worker = jdbc.sql("INSERT INTO workers (id, hostname, capacity, status) VALUES (uuidv7(), 'h', 4, 'ACTIVE') "
                + "RETURNING id").query(UUID.class).single();
    }

    @Test
    void jobsWithOneKeyAreSelectedOneAfterTheOtherInOrderOfUrgency() {
        UUID low = job(owner, "k", 1, "-3 minutes");
        UUID highLate = job(owner, "k", 9, "-1 minute");
        UUID highEarly = job(owner, "k", 9, "-2 minutes");

        for (UUID expected : List.of(highEarly, highLate, low)) {
            assertThat(select()).containsExactly(expected);
            assertThat(select()).as("while it is queued").isEmpty();
            run(expected);
            assertThat(select()).as("while it is running").isEmpty();
            finish(expected, "SUCCEEDED");
        }
        assertThat(select()).isEmpty();
    }

    @Test
    void differentKeysOwnersAndJobsWithoutAKeyDoNotWaitForEachOther() {
        User other = user("ravi", Role.USER);
        UUID a = job(owner, "a", 5, "-4 minutes");
        UUID b = job(owner, "b", 5, "-3 minutes");
        UUID foreign = job(other, "a", 5, "-2 minutes");
        UUID free = job(owner, null, 5, "-1 minute");
        UUID alsoFree = job(owner, null, 5, "0 minutes");
        job(owner, "a", 5, "0 minutes");

        assertThat(select()).containsExactly(a, b, foreign, free, alsoFree);
    }

    @ParameterizedTest
    @CsvSource({"SUCCEEDED", "DEAD", "CANCELLED", "RETRY_WAIT"})
    void everyEndOfAnAttemptReleasesTheKey(String end) {
        UUID first = job(owner, "k", 5, "-2 minutes");
        UUID second = job(owner, "k", 5, "-1 minute");
        assertThat(select()).containsExactly(first);
        if (!end.equals("CANCELLED")) {
            run(first);
        }
        finish(first, end);

        assertThat(select()).containsExactly(second);
    }

    /** A job that is not due yet must not hold up one that is. */
    @Test
    void urgentJobThatIsNotDueYetDoesNotBlockTheKey() {
        job(owner, "k", 9, "1 hour");
        UUID due = job(owner, "k", 0, "-1 minute");

        assertThat(select()).containsExactly(due);
    }

    @Test
    void waitingJobsTakeNoPlaceInTheBatchOrTheQueue() {
        UUID first = job(owner, "k", 9, "-5 minutes");
        for (int i = 0; i < 50; i++) {
            job(owner, "k", 9, "-4 minutes");
        }
        UUID free = job(owner, null, 0, "-1 minute");

        assertThat(selector.select(2, 2)).extracting(SelectedJob::id).containsExactly(first, free);
    }

    @Test
    void concurrentInstancesNeverQueueTwoJobsWithOneKey() throws Exception {
        for (int round = 0; round < 20; round++) {
            for (int key = 0; key < 5; key++) {
                for (int i = 0; i < 4; i++) {
                    job(owner, "key-" + key, i, "-1 minute");
                }
            }

            concurrently(4, this::select);

            assertThat(jdbc.sql("SELECT count(*) FROM jobs WHERE status = 'QUEUED'").query(Integer.class).single())
                    .isEqualTo(5);
            assertThat(jdbc.sql("SELECT min(priority) FROM jobs WHERE status = 'QUEUED'").query(Integer.class)
                    .single()).as("the most urgent of each key").isEqualTo(3);
            jdbc.sql("TRUNCATE jobs CASCADE").update();
        }
    }

    private List<UUID> select() {
        return selector.select(ALL, ALL).stream().map(SelectedJob::id).toList();
    }

    private UUID job(User user, String key, int priority, String due) {
        return jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, priority, status, next_run_at, attempt_limit,
                                  correlation_id, concurrency_key)
                VALUES (uuidv7(), :owner, 'job', 'SIMULATED', '{}', :priority, 'SCHEDULED',
                        now() + CAST(:due AS interval), 3, 'c', CAST(:key AS varchar))
                RETURNING id""")
                .param("owner", user.getId()).param("priority", priority).param("due", due).param("key", key)
                .query(UUID.class).single();
    }

    private void run(UUID job) {
        jdbc.sql("""
                UPDATE jobs SET status = 'RUNNING', attempt = attempt + 1, worker_id = ?,
                    lease_expires_at = now() + interval '1 minute', deadline_at = now() + interval '1 hour'
                WHERE id = ?""").params(worker, job).update();
    }

    private void finish(UUID job, String status) {
        jdbc.sql("""
                UPDATE jobs SET status = ?, worker_id = NULL, lease_expires_at = NULL, deadline_at = NULL,
                    next_run_at = now() + interval '1 hour'
                WHERE id = ?""").params(status, job).update();
    }
}
