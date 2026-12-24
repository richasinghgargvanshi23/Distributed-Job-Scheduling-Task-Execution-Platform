package com.jobscheduler.e2e;

import static com.jobscheduler.e2e.Deployment.encode;
import static com.jobscheduler.e2e.Deployment.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * Builds the images and runs the complete deployment with two workers. The tests share it, because starting it takes
 * a while, and the later ones restart parts of it.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeploymentIT {

    private static final String PASSWORD = "correct horse battery";
    private static final int SLOTS = 8;

    @TempDir
    private static Path directory;

    private static Deployment deployment;
    private static String api;
    private static String prometheus;
    private static String grafana;
    private static String grafanaLogin;
    private static String user;
    private static String finishedJob;

    @BeforeAll
    static void start() throws Exception {
        Map<String, String> settings = Deployment.secrets();
        settings.put("SIMULATED_JOBS_ENABLED", "true");
        settings.put("CONTROL_PLANE_PORT", freePort());
        settings.put("PROMETHEUS_PORT", freePort());
        settings.put("GRAFANA_PORT", freePort());
        api = "http://127.0.0.1:" + settings.get("CONTROL_PLANE_PORT") + "/api/v1";
        prometheus = "http://127.0.0.1:" + settings.get("PROMETHEUS_PORT") + "/api/v1";
        grafana = "http://127.0.0.1:" + settings.get("GRAFANA_PORT") + "/api";
        grafanaLogin = "Basic " + Base64.getEncoder().encodeToString(
                ("admin:" + settings.get("GRAFANA_ADMIN_PASSWORD")).getBytes(StandardCharsets.UTF_8));
        deployment = new Deployment(directory, settings);
        deployment.compose("build");
        startAndWait();
        // rate() needs a sample from before the first job.
        awaitMetric("count(jobscheduler_worker_slots)", 2);
        awaitMetric("count(jobscheduler_jobs_submitted_total)", 4);
        request("POST", api + "/auth/register", null,
                Map.of("username", "asha", "email", "asha@example.com", "password", PASSWORD));
        user = login();
    }

    @AfterAll
    static void remove() throws Exception {
        if (deployment != null) {
            deployment.remove();
        }
    }

    @Test
    @Order(1)
    void workersShareJobsAndPrometheusCountsThem() throws Exception {
        List<String> jobs = new ArrayList<>();
        for (int i = 0; i < 2 * SLOTS; i++) {
            jobs.add(submit(Map.of("durationMs", 3000)));
        }
        String repeated = submit(Map.of("durationMs", 0, "failUntilAttempt", 2));
        String dead = submit(Map.of("durationMs", 0, "failUntilAttempt", 100));
        request("POST", api + "/schedules", user, Map.of("name", "often", "intervalSeconds", 10,
                "job", Map.of("type", "DATA_PROCESSING", "payload", Map.of("records", 1000, "seed", 42))));
        await().atMost(Duration.ofSeconds(20)).until(() ->
                request("GET", api + "/jobs?status=RUNNING", user, null).path("totalItems").asInt() == SLOTS);

        jobs.add(repeated);
        awaitAll(jobs, "SUCCEEDED");
        awaitAll(List.of(dead), "DEAD");

        List<String> workers = new ArrayList<>();
        for (String job : jobs) {
            JsonNode attempts = request("GET", api + "/jobs/" + job + "/executions", user, null).path("items");
            assertThat(attempts.size()).as(job).isEqualTo(job.equals(repeated) ? 2 : 1);
            JsonNode last = attempts.get(attempts.size() - 1);
            assertThat(last.path("status").asString()).isEqualTo("SUCCEEDED");
            workers.add(last.path("workerId").asString());
        }
        assertThat(workers.stream().distinct()).as("both workers took part").hasSize(2);
        finishedJob = jobs.getFirst();

        awaitMetric("sum(jobscheduler_jobs_submitted_total{type=\"SIMULATED\"})", 18);
        awaitMetric("sum(jobscheduler_executions_seconds_count{type=\"SIMULATED\", outcome=\"succeeded\"})", 17);
        awaitMetric("sum(jobscheduler_executions_seconds_count{type=\"SIMULATED\", outcome=\"failed\"})", 4);
        awaitMetric("sum(jobscheduler_executions_retries_total{type=\"SIMULATED\"})", 3);
        awaitMetric("sum(jobscheduler_dead_letters_total{reason=\"attempts_exhausted\"})", 1);
        awaitMetric("max(jobscheduler_dead_letters_open)", 1);
        awaitMetric("max(jobscheduler_workers{status=\"active\"})", 2);
        awaitMetric("max_over_time(sum(jobscheduler_worker_slots_busy)[5m:1s])", SLOTS);
    }

    @Test
    @Order(2)
    void prometheusReachesEveryInstance() throws Exception {
        List<String> targets = new ArrayList<>();
        for (JsonNode target : request("GET", prometheus + "/targets", null, null).path("data").path("activeTargets")) {
            targets.add(target.path("labels").path("job").asString() + " " + target.path("health").asString());
        }
        assertThat(targets).containsExactlyInAnyOrder("control-plane up", "worker up", "worker up", "rabbitmq up",
                "rabbitmq-queues up", "prometheus up");
    }

    @Test
    @Order(3)
    void everyPanelOfEveryDashboardShowsData() throws Exception {
        assertThat(request("GET", grafana + "/datasources/uid/prometheus/health", grafanaLogin, null)
                .path("status").asString()).isEqualTo("OK");
        for (Path file : Deployment.dashboards()) {
            // Read from Grafana rather than from the file, which shows that it has been loaded.
            JsonNode dashboard = request("GET", grafana + "/dashboards/uid/"
                    + Deployment.json(file).path("uid").asString(), grafanaLogin, null).path("dashboard");
            assertThat(dashboard.path("panels").size()).isPositive();
            for (JsonNode panel : dashboard.path("panels")) {
                String name = dashboard.path("title").asString() + ": " + panel.path("title").asString();
                await(name).atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(1))
                        .untilAsserted(() -> assertThat(emptyQueries(panel)).as(name).isEmpty());
            }
        }
    }

    @Test
    @Order(4)
    void labelsContainNoIdentifiers() throws Exception {
        JsonNode series = request("GET", prometheus + "/series?match%5B%5D="
                + encode("{job=~\"control-plane|worker\"}"), null, null).path("data");

        assertThat(series.size()).isBetween(100, 4000);
        Pattern identifier = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-|asha");
        for (JsonNode one : series) {
            assertThat(identifier.matcher(one.toString()).find()).as(one.toString()).isFalse();
        }
    }

    @Test
    @Order(5)
    void anOutageOfRedisIsVisibleAndStopsNothing() throws Exception {
        deployment.compose("stop", "redis");
        awaitMetric("min(jobscheduler_dependency_up{dependency=\"redis\"})", 0);
        assertThat(value("min(jobscheduler_dependency_up{dependency=\"postgresql\"})")).isEqualTo(1);
        awaitAll(List.of(submit(Map.of("durationMs", 0))), "SUCCEEDED");

        deployment.compose("start", "redis");
        awaitMetric("min(jobscheduler_dependency_up{dependency=\"redis\"})", 1);
    }

    @Test
    @Order(6)
    void restartingTheApplicationsLosesNoJobAndRepeatsNone() throws Exception {
        List<String> jobs = new ArrayList<>();
        for (int i = 0; i < 3 * SLOTS; i++) {
            jobs.add(submit(Map.of("durationMs", 2000)));
        }
        await().atMost(Duration.ofSeconds(20)).until(() ->
                request("GET", api + "/jobs?status=RUNNING", user, null).path("totalItems").asInt() == SLOTS);

        deployment.compose("restart", "worker", "control-plane");
        // The restart does not wait until the applications are ready.
        startAndWait();

        awaitAll(jobs, "SUCCEEDED");
        for (String job : jobs) {
            JsonNode attempts = request("GET", api + "/jobs/" + job + "/executions", user, null).path("items");
            assertThat(attempts.valueStream().filter(one -> one.path("status").asString().equals("SUCCEEDED")))
                    .as(attempts.toString()).hasSize(1);
            assertThat(attempts.valueStream().map(one -> one.path("status").asString()))
                    .as("a restart may hand a job back, but never lose it").doesNotContain("LOST", "RUNNING");
        }
    }

    @Test
    @Order(7)
    void dataSurvivesRemovingAllContainers() throws Exception {
        Instant before = Instant.now();
        String history = "max_over_time(sum(jobscheduler_worker_slots_busy)[10m:1s])";
        assertThat(value(history, before)).isEqualTo(SLOTS);

        deployment.compose("down");
        startAndWait();

        user = login();
        JsonNode job = request("GET", api + "/jobs/" + finishedJob, user, null);
        assertThat(job.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(request("GET", api + "/jobs/" + finishedJob + "/executions", user, null).path("items").size())
                .isEqualTo(1);
        assertThat(value(history, before)).as("history of Prometheus").isEqualTo(SLOTS);
        assertThat(request("GET", grafana + "/search?type=dash-db", grafanaLogin, null).size()).isEqualTo(4);
        awaitAll(List.of(submit(Map.of("durationMs", 0))), "SUCCEEDED");
        awaitMetric("sum(jobscheduler_jobs_submitted_total{type=\"SIMULATED\"})", 1);
    }

    private static void startAndWait() throws Exception {
        deployment.compose("up", "--detach", "--wait", "--wait-timeout", "240", "--scale", "worker=2");
    }

    /** Runs the queries of a panel as Grafana does and returns those without any number. */
    private static List<String> emptyQueries(JsonNode panel) throws Exception {
        List<Object> queries = new ArrayList<>();
        for (JsonNode target : panel.path("targets")) {
            queries.add(Map.of("refId", target.path("refId").asString(), "datasource", target.path("datasource"),
                    "expr", target.path("expr").asString(), "range", target.path("range").asBoolean(),
                    "instant", target.path("instant").asBoolean(), "intervalMs", 5000, "maxDataPoints", 500));
        }
        JsonNode results = request("POST", grafana + "/ds/query", grafanaLogin,
                Map.of("from", "now-15m", "to", "now", "queries", queries)).path("results");
        List<String> empty = new ArrayList<>();
        for (JsonNode target : panel.path("targets")) {
            boolean hasNumber = false;
            for (JsonNode frame : results.path(target.path("refId").asString()).path("frames")) {
                JsonNode columns = frame.path("data").path("values");
                // The first column is the time.
                for (int column = 1; column < columns.size(); column++) {
                    hasNumber |= columns.get(column).valueStream().anyMatch(JsonNode::isNumber);
                }
            }
            if (!hasNumber) {
                empty.add(target.path("expr").asString());
            }
        }
        return empty;
    }

    private static String login() throws Exception {
        return "Bearer " + request("POST", api + "/auth/login", null,
                Map.of("username", "asha", "password", PASSWORD)).path("accessToken").asString();
    }

    private static String submit(Map<String, Object> payload) throws Exception {
        return request("POST", api + "/jobs", user, Map.of("name", "job", "type", "SIMULATED", "payload", payload))
                .path("id").asString();
    }

    private static void awaitAll(List<String> jobs, String status) {
        for (String job : jobs) {
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(300)).until(() ->
                    request("GET", api + "/jobs/" + job, user, null).path("status").asString().equals(status));
        }
    }

    private static void awaitMetric(String query, double expected) {
        await(query).atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> assertThat(value(query)).as(query).isEqualTo(expected));
    }

    private static double value(String query) throws Exception {
        return value(query, Instant.now());
    }

    private static double value(String query, Instant time) throws Exception {
        JsonNode result = request("GET", prometheus + "/query?query=" + encode(query) + "&time=" + time, null, null)
                .path("data").path("result");
        return result.isEmpty() ? Double.NaN : Double.parseDouble(result.get(0).path("value").get(1).asString());
    }

    private static String freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return String.valueOf(socket.getLocalPort());
        }
    }
}
