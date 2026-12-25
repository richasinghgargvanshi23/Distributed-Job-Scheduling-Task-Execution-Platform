package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The Docker Compose deployment of the project, under a name, with ports and with secrets of its own. */
final class Deployment {

    static final Path ROOT = Path.of(System.getProperty("project.root")).toAbsolutePath().normalize();
    static final List<String> REQUIRED_SECRETS = List.of(
            "DB_PASSWORD", "REDIS_PASSWORD", "RABBITMQ_PASSWORD", "JWT_SECRET", "GRAFANA_ADMIN_PASSWORD");

    private static final JsonMapper JSON = new JsonMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    record Result(int exitCode, String output) {
    }

    private final String project = "js-e2e-" + UUID.randomUUID().toString().substring(0, 8);
    private final Path environmentFile;
    private final Path log;

    Deployment(Path directory, Map<String, String> settings) throws IOException {
        List<String> lines = new ArrayList<>();
        settings.forEach((name, value) -> lines.add(name + "=" + value));
        environmentFile = Files.write(directory.resolve(project + ".env"), lines);
        log = Files.createDirectories(Path.of(System.getProperty("process.logs"))).resolve("deployment.log");
    }

    /** New random values for everything that must be set. */
    static Map<String, String> secrets() {
        Map<String, String> settings = new LinkedHashMap<>();
        REQUIRED_SECRETS.forEach(name -> settings.put(name, UUID.randomUUID() + "-" + UUID.randomUUID()));
        return settings;
    }

    /** @param files additional to docker-compose.yml */
    Result run(Duration limit, List<String> files, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("docker", "compose", "--project-name", project,
                "--env-file", environmentFile.toString(), "--file", ROOT.resolve("docker-compose.yml").toString()));
        files.forEach(file -> command.addAll(List.of("--file", ROOT.resolve(file).toString())));
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile(environmentFile.getParent(), "compose", ".out");
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        // Variables of the machine would take precedence over the file.
        builder.environment().keySet().removeIf(name -> name.matches(
                "(DB|REDIS|RABBITMQ|JWT|ADMIN|GRAFANA|PROMETHEUS|CONTROL_PLANE|WORKER|COMPOSE|SIMULATED"
                        + "|HTTP_JOB|REGISTRATION)_.*"));
        Process process = builder.start();
        if (!process.waitFor(limit.toSeconds(), TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor();
            throw new IllegalStateException("Not finished after " + limit + ": " + command + Files.readString(output));
        }
        return new Result(process.exitValue(), Files.readString(output));
    }

    String compose(String... arguments) throws IOException, InterruptedException {
        Result result = run(Duration.ofMinutes(10), List.of(), arguments);
        assertThat(result.exitCode()).as(result.output()).isZero();
        return result.output();
    }

    /** Saves the logs and removes everything that belongs to this deployment. */
    void remove() throws IOException, InterruptedException {
        Files.writeString(log, run(Duration.ofMinutes(1), List.of(), "logs", "--no-color").output());
        compose("down", "--volumes", "--rmi", "local", "--remove-orphans");
    }

    /** Sends a request and returns the JSON of a successful response. */
    static JsonNode request(String method, String url, String authorization, Object body)
            throws IOException, InterruptedException {
        HttpResponse<String> response = send(method, url, authorization, body);
        assertThat(response.statusCode()).as("%s %s: %s", method, url, response.body()).isBetween(200, 299);
        return JSON.readTree(response.body());
    }

    static HttpResponse<String> send(String method, String url, String authorization, Object body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonNode json(Path file) throws IOException {
        return JSON.readTree(Files.readString(file));
    }

    static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    static List<Path> dashboards() throws IOException {
        try (var files = Files.list(ROOT.resolve("monitoring/grafana/dashboards"))) {
            return files.sorted().toList();
        }
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
