package com.jobscheduler.controlplane.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.controlplane.auth.ApiIntegrationTest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** Jobs are submitted through the API, which covers the way from a request to its selection. */
class DueJobSelectorIT extends ApiIntegrationTest {

    private static final int ALL = 1000;

    @Autowired
    private DueJobSelector selector;

    @Autowired
    private TransactionTemplate transaction;

    private User owner;
    private String token;

    @BeforeEach
    void createOwner() {
        owner = user("asha", Role.USER);
        token = token(owner);
    }

    @Test
    void immediateJobIsSelectedAtOnce() throws Exception {
        UUID id = submit("priority", 7);

        List<SelectedJob> selected = selector.select(ALL, ALL);

        assertThat(selected).singleElement().satisfies(job -> {
            assertThat(job.id()).isEqualTo(id);
            assertThat(job.priority()).isEqualTo(7);
            assertThat(job.dispatchId()).isNotNull();
            assertThat(job.correlationId()).isEqualTo(job(id).path("correlationId").asString());
        });
        assertThat(job(id).path("status").asString()).isEqualTo("QUEUED");
        assertThat(jdbc.sql("SELECT dispatch_id FROM jobs").query(UUID.class).single())
                .isEqualTo(selected.getFirst().dispatchId());
        assertThat(selector.select(ALL, ALL)).as("already queued").isEmpty();
    }

    @Test
    void delayedJobIsSelectedOnlyWhenItIsDue() throws Exception {
        UUID id = submit("delaySeconds", 2, "priority", 9);
        UUID later = submit("delaySeconds", 3600, "priority", 9);
        assertThat(selector.select(ALL, ALL)).isEmpty();

        List<SelectedJob> selected = new ArrayList<>();
        org.awaitility.Awaitility.await().until(() -> {
            selected.addAll(selector.select(ALL, ALL));
            return !selected.isEmpty();
        });

        assertThat(selected).extracting(SelectedJob::id).containsExactly(id);
        assertThat(jdbc.sql("SELECT queued_at >= next_run_at AND queued_at >= created_at + interval '2 seconds' "
                + "FROM jobs WHERE id = ?").param(id).query(Boolean.class).single()).isTrue();
        assertThat(job(later).path("status").asString()).isEqualTo("SCHEDULED");
    }

    @Test
    void oneTimeJobRunsAtItsRequestedTime() throws Exception {
        Instant runAt = Instant.parse("2027-01-01T02:00:00Z").isAfter(Instant.now())
                ? Instant.parse("2027-01-01T02:00:00Z") : Instant.now().plusSeconds(86_400);
        UUID id = submit("runAt", runAt.toString());
        assertThat(Instant.parse(job(id).path("nextRunAt").asString())).isEqualTo(runAt);
        assertThat(selector.select(ALL, ALL)).isEmpty();

        jdbc.sql("UPDATE jobs SET next_run_at = now()").update();

        assertThat(selector.select(ALL, ALL)).extracting(SelectedJob::id).containsExactly(id);
    }

    @Test
    void higherPriorityGoesFirstThenTheLongestOverdueThenTheId() throws Exception {
        UUID low = submit("priority", 0, "runAt", "2026-06-01T00:00:00Z");
        UUID highLate = submit("priority", 9);
        UUID highEarly = submit("priority", 9);
        UUID middle = submit("priority", 5);
        UUID tieFirst = submit("priority", 3);
        UUID tieSecond = submit("priority", 3);
        UUID future = submit("priority", 9, "delaySeconds", 60);
        jdbc.sql("UPDATE jobs SET next_run_at = '2026-01-02T00:00:00Z' WHERE id <> ?").param(future).update();
        jdbc.sql("UPDATE jobs SET next_run_at = '2026-01-01T00:00:00Z' WHERE id IN (?, ?)")
                .params(highEarly, low).update();

        assertThat(selector.select(ALL, ALL)).extracting(SelectedJob::id)
                .containsExactly(highEarly, highLate, middle, tieFirst, tieSecond, low);
        assertThat(job(future).path("status").asString()).isEqualTo("SCHEDULED");
    }

    @Test
    void smallBatchesFollowTheSameOrder() throws Exception {
        UUID low = submit("priority", 1);
        UUID middle = submit("priority", 5);
        UUID high = submit("priority", 9);

        assertThat(selector.select(2, ALL)).extracting(SelectedJob::id).containsExactly(high, middle);
        UUID urgent = submit("priority", 8);
        assertThat(selector.select(1, ALL)).extracting(SelectedJob::id).containsExactly(urgent);
        assertThat(selector.select(1, ALL)).extracting(SelectedJob::id).containsExactly(low);
    }

    @Test
    void highestPriorityJobTakesTheNextFreePlace() throws Exception {
        UUID first = submit("priority", 1);
        submit("priority", 1);
        assertThat(selector.select(ALL, 1)).extracting(SelectedJob::id).containsExactly(first);
        UUID urgent = submit("priority", 9);
        assertThat(selector.select(ALL, 1)).as("no free place").isEmpty();

        jdbc.sql("UPDATE jobs SET status = 'CANCELLED' WHERE id = ?").param(first).update();

        assertThat(selector.select(ALL, 1)).extracting(SelectedJob::id).containsExactly(urgent);
        assertThat(selector.select(ALL, 0)).as("limit lowered below the current number").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "DEAD", "CANCELLED"})
    void finishedJobsAreNotSelected(String status) throws Exception {
        submit();
        jdbc.sql("UPDATE jobs SET status = ?").param(status).update();

        assertThat(selector.select(ALL, ALL)).isEmpty();
    }

    @Test
    void waitingRetriesAreSelectedWhenDueAndGetANewDispatch() throws Exception {
        UUID id = submit();
        UUID firstDispatch = selector.select(ALL, ALL).getFirst().dispatchId();
        jdbc.sql("UPDATE jobs SET status = 'RETRY_WAIT', attempt = 1, published_at = now()").update();

        SelectedJob retry = selector.select(ALL, ALL).getFirst();

        assertThat(retry.id()).isEqualTo(id);
        assertThat(retry.dispatchId()).isNotEqualTo(firstDispatch);
        assertThat(jdbc.sql("SELECT published_at IS NULL FROM jobs").query(Boolean.class).single()).isTrue();
    }

    @Test
    void concurrentInstancesNeverSelectTheSameJob() throws Exception {
        jdbc.sql("""
                INSERT INTO jobs (id, owner_id, name, type, payload, priority, status, next_run_at, attempt_limit,
                                  correlation_id)
                SELECT uuidv7(), ?, 'job', 'SIMULATED', '{}', n % 10, 'SCHEDULED', now(), 3, 'c'
                FROM generate_series(1, 1000) n""").param(owner.getId()).update();

        List<SelectedJob> selected = concurrently(6, () -> {
            List<SelectedJob> own = new ArrayList<>();
            List<SelectedJob> batch;
            do {
                batch = selector.select(20, ALL * 2);
                own.addAll(batch);
            } while (!batch.isEmpty());
            return own;
        }).stream().flatMap(List::stream).toList();

        assertThat(selected).hasSize(1000).extracting(SelectedJob::id).doesNotHaveDuplicates();
    }

    @Test
    void anInstanceTakesOtherJobsWhileOneIsLocked() throws Exception {
        UUID high = submit("priority", 9);
        UUID low = submit("priority", 1);

        List<SelectedJob> others = transaction.execute(status -> {
            assertThat(selector.select(1, ALL)).extracting(SelectedJob::id).containsExactly(high);
            try {
                return concurrently(1, () -> selector.select(ALL, ALL)).getFirst();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(others).extracting(SelectedJob::id).containsExactly(low);
    }

    private UUID submit(Object... entries) throws Exception {
        MockHttpServletResponse response = send(HttpMethod.POST, "/api/v1/jobs", token,
                with(Map.of("name", "job", "type", "SIMULATED", "payload", Map.of("durationMs", 5)), entries));
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(201);
        return UUID.fromString(body(response).path("id").asString());
    }

    private JsonNode job(UUID id) throws Exception {
        return body(get("/api/v1/jobs/" + id, token));
    }
}
