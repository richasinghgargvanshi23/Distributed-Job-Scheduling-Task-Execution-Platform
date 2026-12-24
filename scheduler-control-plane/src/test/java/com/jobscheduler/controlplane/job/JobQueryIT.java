package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.JobStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

class JobQueryIT extends JobApiTest {

    @Test
    void pagesNewestFirstWithoutGapsOrRepeats() throws Exception {
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            created.addFirst(submitted(asha));
        }
        // Equal timestamps must not disturb the order between pages.
        jdbc.sql("UPDATE jobs SET created_at = now()").update();

        List<String> paged = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            MockHttpServletResponse response = get(JOBS + "?size=2&page=" + page, asha);
            JsonNode body = body(response);
            assertThat(body.path("totalItems").asInt()).isEqualTo(5);
            assertThat(body.path("page").asInt()).isEqualTo(page);
            assertThat(body.path("size").asInt()).isEqualTo(2);
            paged.addAll(ids(response));
        }

        assertThat(paged).isEqualTo(created);
        assertThat(ids(get(JOBS + "?page=9", asha))).isEmpty();
    }

    @Test
    void filtersByStatusTypeAndSchedule() throws Exception {
        String cancelled = submitted(asha);
        cancel(asha, cancelled);
        String data = id(submit(asha, with(request("type", "DATA_PROCESSING"),
                "payload", json.readTree("{\"records\": 1, \"seed\": 1}"))));
        UUID schedule = jdbc.sql("""
                INSERT INTO job_schedules (id, owner_id, name, interval_seconds, job_template, next_fire_at)
                VALUES (uuidv7(), ?, 's', 60, '{}', now()) RETURNING id""")
                .param(ashaUser.getId()).query(UUID.class).single();
        jdbc.sql("UPDATE jobs SET schedule_id = ? WHERE id = ?").params(schedule, UUID.fromString(data)).update();

        assertThat(ids(get(JOBS + "?status=CANCELLED", asha))).containsExactly(cancelled);
        assertThat(ids(get(JOBS + "?type=DATA_PROCESSING", asha))).containsExactly(data);
        assertThat(ids(get(JOBS + "?scheduleId=" + schedule, asha))).containsExactly(data);
        assertThat(ids(get(JOBS + "?status=CANCELLED&type=DATA_PROCESSING", asha))).isEmpty();
    }

    @Test
    void listLeavesOutLargeFields() throws Exception {
        submitted(asha);

        assertThat(body(get(JOBS, asha)).path("items").path(0).propertyNames())
                .contains("id", "status", "version").doesNotContain("payload", "result", "deletedAt");
    }

    @ParameterizedTest
    @CsvSource({"size=0,size", "size=101,size", "page=-1,page", "page=10001,page"})
    void rejectsInvalidPaging(String query, String field) throws Exception {
        MockHttpServletResponse response = get(JOBS + "?" + query, asha);

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(body(response).path("errors").path(0).path("field").asString()).isEqualTo(field);
    }

    @ParameterizedTest
    @CsvSource({"?status=LOST", "?type=SHELL", "?scheduleId=1", "?page=x", "/not-a-uuid"})
    void rejectsValuesOfTheWrongType(String suffix) throws Exception {
        assertProblem(get(JOBS + suffix, asha), 400, "BAD_REQUEST");
    }

    @Test
    void returnsExecutionsInAttemptOrder() throws Exception {
        String id = submitted(asha);
        addExecution(id, 3, "SUCCEEDED", null);
        addExecution(id, 1, "FAILED", "first error");
        addExecution(id, 2, "TIMED_OUT", "too slow");

        JsonNode items = body(get(JOBS + "/" + id + "/executions", asha)).path("items");

        assertThat(items.valueStream().map(item -> item.path("attempt").asInt())).containsExactly(1, 2, 3);
        assertThat(items.path(0).path("error").asString()).isEqualTo("first error");
        assertThat(items.path(1).path("status").asString()).isEqualTo("TIMED_OUT");
        assertThat(items.path(2).path("durationMs").asInt()).isEqualTo(7);
    }

    @Test
    void executionsAreEmptyBeforeTheFirstAttempt() throws Exception {
        MockHttpServletResponse response = get(JOBS + "/" + submitted(asha) + "/executions", asha);

        assertThat(response.getContentAsString()).isEqualTo("{\"items\":[]}");
    }

    @Test
    void showsResultAndErrorOfAFinishedJob() throws Exception {
        String id = submitted(asha);
        setState(id, JobStatus.SUCCEEDED);
        jdbc.sql("UPDATE jobs SET result = '{\"rows\": 3}', last_error = 'earlier'").update();

        assertThat(job(asha, id).path("result").path("rows").asInt()).isEqualTo(3);
        assertThat(job(asha, id).path("lastError").asString()).isEqualTo("earlier");
    }
}
