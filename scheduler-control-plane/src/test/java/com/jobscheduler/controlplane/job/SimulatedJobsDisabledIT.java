package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** With the production default, simulated jobs are refused wherever a job can be described. */
@TestPropertySource(properties = "jobscheduler.jobs.simulated-enabled=false")
class SimulatedJobsDisabledIT extends JobApiTest {

    private static final Map<String, Object> OTHER_TYPE =
            Map.of("name", "job", "type", "DATA_PROCESSING", "payload", Map.of("records", 1, "seed", 1));

    @Test
    void simulatedJobIsRefused() throws Exception {
        assertDisabled(submit(asha, request()), "type");

        assertThat(jobCount()).isZero();
        assertThat(submit(asha, OTHER_TYPE).getStatus()).as("other types still work").isEqualTo(201);
    }

    @Test
    void scheduleOfSimulatedJobsIsRefused() throws Exception {
        Map<String, Object> schedule = Map.of("name", "often", "intervalSeconds", 60,
                "job", Map.of("type", "SIMULATED", "payload", Map.of("durationMs", 5)));

        assertDisabled(send(HttpMethod.POST, "/api/v1/schedules", asha, schedule), "job.type");

        assertThat(jdbc.sql("SELECT count(*) FROM job_schedules").query(Long.class).single()).isZero();
    }

    private void assertDisabled(MockHttpServletResponse response, String field) throws Exception {
        assertProblem(response, 400, "VALIDATION_FAILED");
        JsonNode error = body(response).path("errors").path(0);
        assertThat(error.path("field").asString()).isEqualTo(field);
        assertThat(error.path("message").asString()).isEqualTo("SIMULATED jobs are disabled");
    }
}
