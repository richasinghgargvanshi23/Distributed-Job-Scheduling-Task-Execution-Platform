package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.dockerjava.api.DockerClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

class ApplicationStartupIT {

    private static final Pattern ACCESS_TOKEN = Pattern.compile("\"accessToken\":\"([^\"]+)\"");

    private final String jwtSecret = UUID.randomUUID().toString();
    private final String adminPassword = UUID.randomUUID().toString();
    private final String userPassword = UUID.randomUUID().toString();

    @Test
    void separateProcessesManageJobsAndSurviveOutages() throws Exception {
        try (PostgreSQLContainer database = new PostgreSQLContainer("postgres:18.7");
                GenericContainer<?> redis = new GenericContainer<>("redis:8.12.2-alpine")
                        .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "test")) {
            database.start();
            redis.start();
            Map<String, String> settings = Map.of(
                    "REDIS_HOST", redis.getHost(),
                    "REDIS_PORT", String.valueOf(redis.getFirstMappedPort()),
                    "REDIS_PASSWORD", "test",
                    "JWT_SECRET", jwtSecret,
                    "ADMIN_USERNAME", "root",
                    "ADMIN_EMAIL", "root@example.com",
                    "ADMIN_PASSWORD", adminPassword);
            try (ApplicationProcess controlPlane =
                    ApplicationProcess.controlPlane("control-plane", database, settings)) {
                // Workers validate the schema at startup, so the control plane must migrate it first.
                Platform.awaitReady(controlPlane);
                try (ApplicationProcess firstWorker = ApplicationProcess.worker("worker-1", database, Map.of());
                        ApplicationProcess secondWorker = ApplicationProcess.worker("worker-2", database, Map.of())) {
                    // They run, but cannot take jobs without a broker.
                    Platform.awaitStarted(503, firstWorker, secondWorker);
                    assertThat(List.of(controlPlane.pid(), firstWorker.pid(), secondWorker.pid()))
                            .doesNotHaveDuplicates();

                    checkAccess(controlPlane);
                    checkJobLifecycle(controlPlane);
                    checkDatabaseOutage(database, controlPlane);
                    redis.stop();
                    assertThat(login(controlPlane, "asha", userPassword).statusCode())
                            .as("login without Redis").isEqualTo(200);

                    checkLogs(controlPlane, firstWorker, secondWorker);
                }
            }
        }
    }

    private void checkAccess(ApplicationProcess controlPlane) throws Exception {
        HttpResponse<String> registered = controlPlane.post("/api/v1/auth/register",
                "{\"username\":\"asha\",\"email\":\"asha@example.com\",\"password\":\"" + userPassword + "\"}");
        assertThat(registered.statusCode()).isEqualTo(201);

        String user = token(login(controlPlane, "asha", userPassword));
        String admin = token(login(controlPlane, "root", adminPassword));
        assertThat(controlPlane.get("/api/v1/auth/me", user).body()).contains("\"username\":\"asha\"");
        assertThat(controlPlane.get("/api/v1/workers", user).statusCode()).isEqualTo(403);
        assertThat(controlPlane.get("/api/v1/workers?status=ACTIVE", admin).body()).contains("\"totalItems\":2");
        assertThat(controlPlane.get("/api/v1/auth/me", user + "x").statusCode()).isEqualTo(401);
    }

    private void checkJobLifecycle(ApplicationProcess controlPlane) throws Exception {
        String user = token(login(controlPlane, "asha", userPassword));
        String admin = token(login(controlPlane, "root", adminPassword));
        String job = """
                {"name": "figures", "type": "DATA_PROCESSING", "payload": {"records": 10, "seed": 1}}""";

        HttpResponse<String> created =
                controlPlane.send("POST", "/api/v1/jobs", user, job, "Idempotency-Key", "first");
        assertThat(created.statusCode()).isEqualTo(201);
        String path = created.headers().firstValue("Location").orElseThrow();
        HttpResponse<String> repeated =
                controlPlane.send("POST", "/api/v1/jobs", user, job, "Idempotency-Key", "first");
        assertThat(repeated.statusCode()).isEqualTo(200);
        assertThat(repeated.headers().firstValue("Location")).contains(path);

        assertThat(controlPlane.get("/api/v1/jobs", user).body()).contains("\"totalItems\":1");
        assertThat(controlPlane.send("PATCH", path, user, "{\"version\": 0, \"priority\": 9}").body())
                .contains("\"priority\":9");
        assertThat(controlPlane.send("POST", path + "/cancel", admin, "").statusCode()).isEqualTo(403);
        assertThat(controlPlane.send("DELETE", path, user, "").statusCode()).as("not finished").isEqualTo(409);
        assertThat(controlPlane.send("POST", path + "/cancel", user, "").body())
                .contains("\"status\":\"CANCELLED\"");
        assertThat(controlPlane.get(path + "/executions", user).body()).isEqualTo("{\"items\":[]}");
        assertThat(controlPlane.send("DELETE", path, user, "").statusCode()).isEqualTo(204);
        assertThat(controlPlane.get(path, user).statusCode()).isEqualTo(404);
        assertThat(controlPlane.get(path + "?includeDeleted=true", admin).body()).contains("\"deletedBy\":\"");
    }

    private void checkDatabaseOutage(PostgreSQLContainer database, ApplicationProcess... processes)
            throws Exception {
        DockerClient docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(database.getContainerId()).exec();
        awaitReadiness(503, processes);
        HttpResponse<String> response = login(processes[0], "asha", userPassword);
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("SERVICE_UNAVAILABLE").doesNotContain("jdbc");
        docker.unpauseContainerCmd(database.getContainerId()).exec();
        awaitReadiness(200, processes);
    }

    private void checkLogs(ApplicationProcess... processes) throws Exception {
        for (ApplicationProcess process : processes) {
            assertThat(Files.readAllLines(process.log())).isNotEmpty()
                    .as("the prod profile writes every log line as JSON")
                    .allMatch(line -> line.startsWith("{") && line.endsWith("}"));
            assertThat(Files.readString(process.log())).doesNotContain(jwtSecret, adminPassword, userPassword);
        }
    }

    private static HttpResponse<String> login(ApplicationProcess process, String username, String password)
            throws Exception {
        return process.post("/api/v1/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
    }

    private static String token(HttpResponse<String> login) {
        Matcher matcher = ACCESS_TOKEN.matcher(login.body());
        assertThat(matcher.find()).as("login succeeded with status %s", login.statusCode()).isTrue();
        return matcher.group(1);
    }

    private static void awaitReadiness(int status, ApplicationProcess... processes) {
        for (ApplicationProcess process : processes) {
            await().atMost(Duration.ofSeconds(60)).until(() -> process.readiness() == status);
        }
    }
}
