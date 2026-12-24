package com.jobscheduler.e2e;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A packaged application running in its own JVM, as it would in a deployment. */
final class ApplicationProcess implements AutoCloseable {

    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private final Process process;
    private final int port;
    private final int managementPort;
    private final Path log;

    private ApplicationProcess(Process process, int port, int managementPort, Path log) {
        this.process = process;
        this.port = port;
        this.managementPort = managementPort;
        this.log = log;
    }

    static ApplicationProcess controlPlane(String name, PostgreSQLContainer database, Map<String, String> settings)
            throws IOException {
        int port = freePort();
        int managementPort = freePort();
        Map<String, String> environment = new HashMap<>(settings);
        environment.put("CONTROL_PLANE_PORT", String.valueOf(port));
        environment.put("CONTROL_PLANE_MANAGEMENT_PORT", String.valueOf(managementPort));
        environment.put("MANAGEMENT_SERVER_ADDRESS", "127.0.0.1");
        return start(name, "control-plane.jar", port, managementPort, database, environment);
    }

    static ApplicationProcess worker(String name, PostgreSQLContainer database, Map<String, String> settings)
            throws IOException {
        int managementPort = freePort();
        Map<String, String> environment = new HashMap<>(settings);
        environment.put("WORKER_MANAGEMENT_PORT", String.valueOf(managementPort));
        // Windows cannot ask another process to end gracefully, so tests do it through this endpoint.
        environment.put("MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE", "health,prometheus,shutdown");
        environment.put("MANAGEMENT_ENDPOINT_SHUTDOWN_ACCESS", "unrestricted");
        return start(name, "worker.jar", managementPort, managementPort, database, environment);
    }

    private static ApplicationProcess start(
            String name, String jarProperty, int port, int managementPort, PostgreSQLContainer database,
            Map<String, String> environment) throws IOException {
        Path logs = Files.createDirectories(Path.of(System.getProperty("process.logs")));
        Path log = logs.resolve(name + ".log");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m",
                "-jar", Path.of(System.getProperty(jarProperty)).normalize().toString());
        builder.environment().putAll(environment);
        // Without a broker of its own, a test shows what works while RabbitMQ is down.
        builder.environment().putIfAbsent("RABBITMQ_HOST", "127.0.0.1");
        builder.environment().putIfAbsent("RABBITMQ_PORT", String.valueOf(freePort()));
        builder.environment().putIfAbsent("RABBITMQ_USERNAME", "unused");
        builder.environment().putIfAbsent("RABBITMQ_PASSWORD", "unused");
        builder.environment().putIfAbsent("DB_URL", database.getJdbcUrl());
        builder.environment().put("DB_USERNAME", database.getUsername());
        builder.environment().put("DB_PASSWORD", database.getPassword());
        builder.environment().put("SPRING_PROFILES_ACTIVE", "prod");
        // Loopback keeps the Windows firewall from prompting.
        builder.environment().put("SERVER_ADDRESS", "127.0.0.1");
        Process process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        return new ApplicationProcess(process, port, managementPort, log);
    }

    /** HTTP status of the readiness probe, or 0 if the application does not answer. */
    int readiness() throws InterruptedException {
        if (!process.isAlive()) {
            throw new IllegalStateException("Process exited with code " + process.exitValue() + ", see " + log);
        }
        URI uri = URI.create("http://127.0.0.1:" + managementPort + "/actuator/health/readiness");
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).build();
        try {
            return CLIENT.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException notAnswering) {
            return 0;
        }
    }

    String metrics() throws IOException, InterruptedException {
        URI uri = URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus");
        return CLIENT.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    HttpResponse<String> get(String path, String token) throws IOException, InterruptedException {
        return send(request(path).header("Authorization", "Bearer " + token));
    }

    HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
        return send(request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    HttpResponse<String> send(String method, String path, String token, String json, String... headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = request(path).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return send(request);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(30));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    long pid() {
        return process.pid();
    }

    Path log() {
        return log;
    }

    /** Shuts a worker down gracefully. Returns its exit code. */
    int shutDown(Duration limit) throws IOException, InterruptedException {
        URI uri = URI.create("http://127.0.0.1:" + managementPort + "/actuator/shutdown");
        CLIENT.send(HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("Still running after " + limit + ", see " + log);
        }
        return process.exitValue();
    }

    /** Ends the process at once, without a graceful shutdown. */
    void kill() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
