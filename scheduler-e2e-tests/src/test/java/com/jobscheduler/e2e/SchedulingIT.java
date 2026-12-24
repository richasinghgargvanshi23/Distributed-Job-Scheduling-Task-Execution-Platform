package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

class SchedulingIT {

    private static final int INTERVAL = 10;

    private final String password = UUID.randomUUID().toString();

    @Test
    void separateProcessesShareASchedulerThatSurvivesKills() throws Exception {
        try (PostgreSQLContainer database = new PostgreSQLContainer("postgres:18.7");
                GenericContainer<?> redis = new GenericContainer<>("redis:8.12.2-alpine")
                        .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "test")) {
            database.start();
            redis.start();
            Map<String, String> settings = Map.of(
                    "REDIS_HOST", redis.getHost(),
                    "REDIS_PORT", String.valueOf(redis.getFirstMappedPort()),
                    "REDIS_PASSWORD", "test",
                    "JWT_SECRET", UUID.randomUUID().toString(),
                    "ADMIN_USERNAME", "root",
                    "ADMIN_EMAIL", "root@example.com",
                    "ADMIN_PASSWORD", password);
            try (ApplicationProcess first = ApplicationProcess.controlPlane("scheduler-1", database, settings);
                    ApplicationProcess second = ApplicationProcess.controlPlane("scheduler-2", database, settings)) {
                Platform.awaitReady(first, second);
                createSchedule(first);
                awaitFirings(database, 3);
                first.kill();
                awaitFirings(database, 5);
                second.kill();
            }
            List<Long> beforeOutage = firings(database);
            long lastBeforeOutage = beforeOutage.getLast();
            assertEvenlySpaced(beforeOutage);

            // Long enough to miss at least two firings.
            await().atMost(Duration.ofSeconds(60))
                    .until(() -> databaseTime(database) > lastBeforeOutage + 3 * INTERVAL);
            assertThat(firings(database)).isEqualTo(beforeOutage);

            long restarted = databaseTime(database);
            try (ApplicationProcess third = ApplicationProcess.controlPlane("scheduler-3", database, settings)) {
                Platform.awaitReady(third);
                awaitFirings(database, beforeOutage.size() + 2);
                List<Long> afterOutage = firings(database)
                        .subList(beforeOutage.size(), beforeOutage.size() + 2);
                assertThat(afterOutage.getFirst()).as("one job makes up for the missed firings")
                        .isEqualTo(lastBeforeOutage + INTERVAL);
                assertThat(afterOutage.getLast()).as("then the original times continue").isGreaterThan(restarted);
                assertThat((afterOutage.getLast() - lastBeforeOutage) % INTERVAL).isZero();
            }
        }
    }

    private void createSchedule(ApplicationProcess process) throws Exception {
        HttpResponse<String> login = process.post("/api/v1/auth/login",
                "{\"username\":\"root\",\"password\":\"" + password + "\"}");
        String token = login.body().replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
        HttpResponse<String> created = process.send("POST", "/api/v1/schedules", token, """
                {"name": "often", "intervalSeconds": %d, "overlapPolicy": "ALLOW",
                 "job": {"type": "DATA_PROCESSING", "payload": {"records": 10, "seed": 1}}}""".formatted(INTERVAL));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    }

    private static void assertEvenlySpaced(List<Long> firings) {
        for (int i = 1; i < firings.size(); i++) {
            assertThat(firings.get(i) - firings.get(i - 1)).as("firings %s", firings).isEqualTo(INTERVAL);
        }
    }

    private static void awaitFirings(PostgreSQLContainer database, int count) {
        await().atMost(Duration.ofSeconds(60)).until(() -> firings(database).size() >= count);
    }

    /** Planned times in seconds. Duplicates would appear twice. */
    private static List<Long> firings(PostgreSQLContainer database) throws Exception {
        return query(database, "SELECT floor(extract(epoch FROM scheduled_for))::bigint FROM jobs ORDER BY 1")
                .lines().map(Long::valueOf).toList();
    }

    private static long databaseTime(PostgreSQLContainer database) throws Exception {
        return Long.parseLong(query(database, "SELECT floor(extract(epoch FROM now()))::bigint").strip());
    }

    private static String query(PostgreSQLContainer database, String sql) throws Exception {
        var result = database.execInContainer(
                "psql", "-U", database.getUsername(), "-d", database.getDatabaseName(), "-tAc", sql);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout();
    }
}
