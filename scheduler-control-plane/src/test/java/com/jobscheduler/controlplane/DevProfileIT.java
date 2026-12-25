package com.jobscheduler.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.testsupport.PostgresTestConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("dev")
@Import(PostgresTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class DevProfileIT {

    @LocalServerPort
    private int apiPort;

    @Test
    void servesApiDocumentation() throws Exception {
        assertThat(get("/v3/api-docs").body()).contains("\"openapi\"");
        assertThat(get("/swagger-ui/index.html").statusCode()).isEqualTo(200);
    }

    @Test
    void documentsHowToAuthenticate() throws Exception {
        assertThat(get("/v3/api-docs").body())
                .contains("/api/v1/auth/login", "\"scheme\":\"bearer\"")
                .doesNotContain("CurrentUser", "passwordHash");
    }

    /** What the endpoints really answer is tested elsewhere; this compares the documentation with it. */
    @ParameterizedTest
    @CsvSource({
        "post,   /api/v1/auth/register,              201 400 403 409 413 429 503",
        "post,   /api/v1/auth/login,                 200 400 401 413 429 503",
        "get,    /api/v1/auth/me,                    200 401 503",
        "post,   /api/v1/jobs,                       200 201 400 401 409 413 503",
        "get,    /api/v1/jobs,                       200 400 401 403 503",
        "get,    /api/v1/jobs/{id},                  200 400 401 403 404 503",
        "patch,  /api/v1/jobs/{id},                  200 400 401 403 404 409 413 503",
        "delete, /api/v1/jobs/{id},                  204 400 401 403 404 409 503",
        "post,   /api/v1/jobs/{id}/cancel,           200 400 401 403 404 409 503",
        "post,   /api/v1/schedules,                  201 400 401 409 413 503",
        "patch,  /api/v1/schedules/{id},             200 400 401 403 404 409 413 503",
        "delete, /api/v1/schedules/{id},             204 400 401 403 404 503",
        "post,   /api/v1/schedules/{id}/pause,       200 400 401 403 404 503",
        "post,   /api/v1/schedules/preview,          200 400 401 413 503",
        "post,   /api/v1/dead-letters/{id}/requeue,  200 400 401 403 404 409 503",
        "get,    /api/v1/stats,                      200 401 403 503"})
    void documentsEveryStatus(String method, String path, String statuses) throws Exception {
        JsonNode api = JsonMapper.shared().readTree(get("/v3/api-docs").body());
        JsonNode responses = api.path("paths").path(path).path(method).path("responses");

        assertThat(responses.propertyNames()).containsExactlyInAnyOrder(statuses.split(" "));
        responses.propertyStream().forEach(response -> {
            JsonNode content = response.getValue().path("content");
            if (response.getKey().startsWith("2")) {
                assertThat(content.isEmpty()).as("%s has a body", response.getKey())
                        .isEqualTo(response.getKey().equals("204"));
                assertThat(content.toString()).doesNotContain("Problem");
            } else {
                assertThat(content.path("application/problem+json").path("schema").path("$ref").asString())
                        .isEqualTo("#/components/schemas/Problem");
            }
        });
        assertThat(api.path("components").path("schemas").path("Problem").path("properties").propertyNames())
                .contains("code", "errors");
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        URI uri = URI.create("http://127.0.0.1:" + apiPort + path);
        return HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
    }
}
