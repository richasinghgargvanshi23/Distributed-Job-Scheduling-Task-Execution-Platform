package com.jobscheduler.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jobscheduler.common.testsupport.PostgresTestConfiguration;
import com.jobscheduler.common.testsupport.RabbitTestConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Import;

@Import({PostgresTestConfiguration.class, RabbitTestConfiguration.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"jobscheduler.worker.auto-startup=true", "management.prometheus.metrics.export.enabled=true"})
class WorkerApplicationIT {

    @LocalServerPort
    private int port;

    @Autowired
    private SmartLifecycle workerLifecycle;

    @Test
    void reportsHealthAndMetricsAndIsNotReadyOnceStopped() throws Exception {
        await().atMost(Duration.ofSeconds(20)).until(() -> get("health/readiness").statusCode() == 200);
        assertThat(get("health/readiness").body()).as("no details").isEqualTo("{\"status\":\"UP\"}");
        assertThat(get("prometheus").body())
                .contains("jobscheduler_worker_slots 4.0", "jobscheduler_worker_slots_busy 0.0",
                        "jobscheduler_worker_ready 1.0", "jobscheduler_executions_seconds_bucket{");

        workerLifecycle.stop();

        assertThat(get("health/readiness").statusCode()).isEqualTo(503);
        assertThat(get("prometheus").body()).contains("jobscheduler_worker_ready 0.0");
        assertThat(get("health/liveness").statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/" + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
