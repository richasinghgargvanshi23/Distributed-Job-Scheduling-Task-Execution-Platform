package com.jobscheduler.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.testsupport.PostgresTestConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

@Import(PostgresTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class ControlPlaneApplicationIT {

    private final HttpClient client = HttpClient.newHttpClient();

    @LocalServerPort
    private int apiPort;

    @LocalManagementPort
    private int managementPort;

    @Test
    void reportsReadinessWithoutDetails() throws Exception {
        HttpResponse<String> response = get(managementPort, "/actuator/health/readiness");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
    }

    @Test
    void doesNotServeActuatorOnTheApiPort() throws Exception {
        assertThat(get(apiPort, "/actuator/health").statusCode()).isEqualTo(404);
    }

    @Test
    void exposesOnlyTheHealthEndpoint() throws Exception {
        assertThat(get(managementPort, "/actuator/env").statusCode()).isEqualTo(404);
    }

    @Test
    void disablesApiDocumentationByDefault() throws Exception {
        assertThat(get(apiPort, "/v3/api-docs").statusCode()).isEqualTo(404);
        assertThat(get(apiPort, "/swagger-ui/index.html").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        URI uri = URI.create("http://localhost:" + port + path);
        return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
    }
}
