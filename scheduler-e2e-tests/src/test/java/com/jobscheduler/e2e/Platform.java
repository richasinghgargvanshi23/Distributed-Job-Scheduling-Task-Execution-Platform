package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/** PostgreSQL, RabbitMQ and Redis, and the settings with which the applications reach them. */
final class Platform implements AutoCloseable {

    static final String ADMIN = "root";

    /** Generous, because a laptop on battery starts the applications several times more slowly. */
    private static final Duration STARTUP_LIMIT = Duration.ofMinutes(3);

    final PostgreSQLContainer database = new PostgreSQLContainer("postgres:18.7");
    final RabbitMQContainer broker = new RabbitMQContainer("rabbitmq:4.4.2-management-alpine");
    final String adminPassword = UUID.randomUUID().toString();
    final GenericContainer<?> redis = new GenericContainer<>("redis:8.12.2-alpine")
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "test");
    private final String jwtSecret = UUID.randomUUID().toString();

    Platform() {
        database.start();
        broker.start();
        redis.start();
    }

    ApplicationProcess controlPlane(String name, Map<String, String> extraSettings) throws IOException {
        Map<String, String> settings = brokerSettings(extraSettings);
        settings.put("REDIS_HOST", redis.getHost());
        settings.put("REDIS_PORT", String.valueOf(redis.getFirstMappedPort()));
        settings.put("REDIS_PASSWORD", "test");
        settings.put("JWT_SECRET", jwtSecret);
        settings.put("ADMIN_USERNAME", ADMIN);
        settings.put("ADMIN_EMAIL", "root@example.com");
        settings.put("ADMIN_PASSWORD", adminPassword);
        return ApplicationProcess.controlPlane(name, database, settings);
    }

    ApplicationProcess worker(String name, Map<String, String> extraSettings) throws IOException {
        return ApplicationProcess.worker(name, database, brokerSettings(extraSettings));
    }

    private Map<String, String> brokerSettings(Map<String, String> extraSettings) {
        Map<String, String> settings = new HashMap<>(extraSettings);
        settings.put("RABBITMQ_HOST", broker.getHost());
        settings.put("RABBITMQ_PORT", String.valueOf(broker.getAmqpPort()));
        settings.put("RABBITMQ_USERNAME", broker.getAdminUsername());
        settings.put("RABBITMQ_PASSWORD", broker.getAdminPassword());
        return settings;
    }

    static void awaitReady(ApplicationProcess... processes) {
        awaitStarted(200, processes);
    }

    /** @param readiness what a started process answers; 503 if it lacks something that it needs */
    static void awaitStarted(int readiness, ApplicationProcess... processes) {
        for (ApplicationProcess process : processes) {
            await().atMost(STARTUP_LIMIT).until(() -> process.readiness() == readiness);
        }
    }

    String query(String sql) throws Exception {
        return output(database, "psql", "-U", database.getUsername(), "-d", database.getDatabaseName(), "-tAc", sql);
    }

    int count(String fromAndCondition) throws Exception {
        return Integer.parseInt(query("SELECT count(*) FROM " + fromAndCondition));
    }

    /** Messages in the job queue, whether ready or held by a worker. */
    int messages() throws Exception {
        return output(broker, "rabbitmqctl", "-q", "--no-table-headers", "list_queues", "name", "messages").lines()
                .filter(line -> line.startsWith("jobs.queue"))
                .mapToInt(line -> Integer.parseInt(line.split("\\s+")[1])).sum();
    }

    static String output(GenericContainer<?> container, String... command) throws Exception {
        Container.ExecResult result = container.execInContainer(command);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout().strip();
    }

    @Override
    public void close() {
        redis.stop();
        broker.stop();
        database.stop();
    }
}
