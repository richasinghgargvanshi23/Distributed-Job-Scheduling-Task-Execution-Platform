package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.dockerjava.api.DockerClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

/** Jobs submitted through the API and executed by workers that are separate processes. */
class JobExecutionIT {

    private static final int CAPACITY = 2;

    private static final Map<String, String> WORKER = Map.of(
            "WORKER_CAPACITY", String.valueOf(CAPACITY),
            "WORKER_DRAIN_TIMEOUT", "1s",
            "JOBSCHEDULER_WORKER_DATABASERETRYDELAY", "1s");

    private static Platform platform;
    private static ApplicationProcess controlPlane;
    private static String admin;
    private String user;

    @BeforeAll
    static void startControlPlane() throws Exception {
        platform = new Platform();
        controlPlane = platform.controlPlane("execution-control-plane", Map.of("SIMULATED_JOBS_ENABLED", "true"));
        Platform.awaitReady(controlPlane);
        admin = login(Platform.ADMIN, platform.adminPassword);
    }

    @AfterAll
    static void stopEverything() {
        controlPlane.close();
        platform.close();
    }

    /** Every test has an owner of its own, so it sees only its own jobs. */
    @BeforeEach
    void createOwner() throws Exception {
        String name = "user-" + UUID.randomUUID().toString().substring(0, 8);
        String password = UUID.randomUUID().toString();
        assertThat(controlPlane.post("/api/v1/auth/register", """
                {"username": "%s", "email": "%s@example.com", "password": "%s"}""".formatted(name, name, password))
                .statusCode()).isEqualTo(201);
        user = login(name, password);
    }

    @Test
    void threeWorkerProcessesShareTheJobsAndRunEachOnce() throws Exception {
        try (ApplicationProcess first = platform.worker("sharing-1", WORKER);
                ApplicationProcess second = platform.worker("sharing-2", WORKER);
                ApplicationProcess third = platform.worker("sharing-3", WORKER)) {
            Platform.awaitReady(first, second, third);
            List<String> jobs = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                jobs.add(submit("SIMULATED", "{\"durationMs\": 400}"));
            }
            String data = submit("DATA_PROCESSING", "{\"records\": 1000, \"seed\": 42}");
            String report = submit("REPORT_GENERATION",
                    "{\"from\": \"2026-01-01T00:00:00Z\", \"to\": \"2026-12-31T00:00:00Z\"}");
            jobs.addAll(List.of(data, report));

            awaitAll(jobs, "SUCCEEDED");

            String executions = "job_executions WHERE job_id IN (" + quoted(jobs) + ")";
            assertThat(platform.count(executions + " AND status = 'SUCCEEDED' AND attempt = 1")).isEqualTo(62);
            assertThat(platform.count(executions)).isEqualTo(62);
            assertThat(platform.query("SELECT count(DISTINCT worker_id) FROM " + executions)).isEqualTo("3");
            assertThat(Integer.parseInt(mostAtOnce())).as("jobs at once in one worker").isEqualTo(CAPACITY);
            assertThat(controlPlane.get("/api/v1/jobs/" + data, user).body())
                    .contains("\"status\":\"SUCCEEDED\"", "\"sha256\"", "\"attempt\":1", "\"workerId\":null");
            assertThat(controlPlane.get("/api/v1/jobs/" + report, user).body()).contains("type,status,jobs,attempts");
            assertThat(controlPlane.get("/api/v1/jobs/" + data + "/executions", user).body())
                    .containsOnlyOnce("\"attempt\"").contains("\"status\":\"SUCCEEDED\"");
            assertThat(controlPlane.get("/api/v1/workers?status=ACTIVE", admin).body())
                    .contains(platform.query("SELECT DISTINCT worker_id FROM " + executions).lines().toList());
            await().atMost(Duration.ofSeconds(10)).until(() -> platform.messages() == 0);
            assertThat(Files.readAllLines(first.log())).allMatch(line -> line.startsWith("{") && line.endsWith("}"))
                    .anyMatch(line -> line.contains("Succeeded after") && line.contains("\"jobId\"")
                            && line.contains("\"workerId\"") && line.contains("\"correlationId\""));
            assertThat(first.metrics())
                    .containsPattern("jobscheduler_executions_seconds_count\\{outcome=\"succeeded\",type=\"SIMULATED\"} [1-9]")
                    .containsPattern("jobscheduler_worker_messages_total\\{result=\"claimed\"} [1-9]");
        }
    }

    @Test
    void failedJobsAreRepeatedUntilTheySucceedOrRunOutOfAttempts() throws Exception {
        try (ApplicationProcess worker = platform.worker("failing", WORKER)) {
            Platform.awaitReady(worker);
            String recovering = submit("SIMULATED", "{\"durationMs\": 0, \"failUntilAttempt\": 3}");
            String hopeless = submit("SIMULATED", "{\"durationMs\": 0, \"failUntilAttempt\": 100}");

            awaitAll(List.of(recovering), "SUCCEEDED");
            awaitAll(List.of(hopeless), "DEAD");

            assertThat(platform.query("SELECT string_agg(status, ',' ORDER BY attempt) FROM job_executions "
                    + "WHERE job_id = '" + recovering + "'")).isEqualTo("FAILED,FAILED,SUCCEEDED");
            assertThat(controlPlane.get("/api/v1/jobs/" + hopeless, user).body())
                    .contains("\"attempt\":3", "\"lastError\":\"Simulated failure of attempt 3\"");
            await().atMost(Duration.ofSeconds(10)).until(() -> platform.messages() == 0);
            assertThat(platform.count("dead_letters WHERE reason = 'ATTEMPTS_EXHAUSTED' AND job_id = '"
                    + hopeless + "'")).as("the dead-letter consumer adds no second one").isEqualTo(1);
        }
    }

    @Test
    void workerThatShutsDownHandsItsJobToAnother() throws Exception {
        try (ApplicationProcess leaving = platform.worker("leaving", WORKER)) {
            Platform.awaitReady(leaving);
            String job = submit("SIMULATED", "{\"durationMs\": 5000}");
            awaitAll(List.of(job), "RUNNING");
            String leavingId = platform.query("SELECT worker_id FROM jobs WHERE id = '" + job + "'");

            // The endpoint ends the context, after which the process exits by itself.
            assertThat(leaving.shutDown(Duration.ofSeconds(20))).isZero();

            assertThat(controlPlane.get("/api/v1/workers/" + leavingId, admin).body())
                    .contains("\"status\":\"STOPPED\"", "\"runningJobs\":0");
            try (ApplicationProcess taking = platform.worker("taking-over", WORKER)) {
                Platform.awaitReady(taking);
                awaitAll(List.of(job), "SUCCEEDED");
                assertThat(platform.query("SELECT string_agg(status, ',' ORDER BY attempt) FROM job_executions "
                        + "WHERE job_id = '" + job + "'")).isEqualTo("INTERRUPTED,SUCCEEDED");
                assertThat(platform.query("SELECT count(DISTINCT worker_id) FROM job_executions WHERE job_id = '"
                        + job + "'")).isEqualTo("2");
            }
        }
    }

    @Test
    void outagesDuringExecutionLoseAndRepeatNothing() throws Exception {
        try (ApplicationProcess first = platform.worker("outage-1", WORKER);
                ApplicationProcess second = platform.worker("outage-2", WORKER)) {
            Platform.awaitReady(first, second);
            List<String> jobs = submitFour("{\"durationMs\": 4000}");
            awaitAll(jobs, "RUNNING");
            Platform.output(platform.broker, "rabbitmqctl", "stop_app");
            Platform.output(platform.broker, "rabbitmqctl", "start_app");
            jobs.addAll(submitFour("{\"durationMs\": 4000}"));
            awaitAll(jobs.subList(0, 4), "SUCCEEDED");
            awaitAll(jobs.subList(4, 8), "RUNNING");

            DockerClient docker = DockerClientFactory.instance().client();
            docker.pauseContainerCmd(platform.database.getContainerId()).exec();
            try {
                await().pollDelay(Duration.ofSeconds(6)).until(() -> true);
            } finally {
                docker.unpauseContainerCmd(platform.database.getContainerId()).exec();
            }

            awaitAll(jobs, "SUCCEEDED");
            assertThat(platform.count("job_executions WHERE job_id IN (" + quoted(jobs) + ")")).isEqualTo(8);
            Platform.awaitReady(first, second);
        }
    }

    private List<String> submitFour(String payload) throws Exception {
        List<String> jobs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            jobs.add(submit("SIMULATED", payload));
        }
        return jobs;
    }

    private String submit(String type, String payload) throws Exception {
        HttpResponse<String> response = controlPlane.send("POST", "/api/v1/jobs", user, """
                {"name": "job", "type": "%s", "payload": %s, "retry": {"initialDelayMs": 100}}"""
                .formatted(type, payload));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return response.headers().firstValue("Location").orElseThrow().replace("/api/v1/jobs/", "");
    }

    private static void awaitAll(List<String> jobs, String status) {
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(300)).until(() ->
                platform.count("jobs WHERE status = '" + status + "' AND id IN (" + quoted(jobs) + ")")
                        == jobs.size());
    }

    /** The largest number of executions that one worker had in progress at the start of any of them. */
    private static String mostAtOnce() throws Exception {
        return platform.query("""
                SELECT max((SELECT count(*) FROM job_executions b
                            WHERE b.worker_id = a.worker_id AND b.started_at <= a.started_at
                              AND b.finished_at > a.started_at))
                FROM job_executions a""");
    }

    private static String quoted(List<String> ids) {
        return "'" + String.join("','", ids) + "'";
    }

    private static String login(String username, String password) throws Exception {
        String body = controlPlane.post("/api/v1/auth/login",
                "{\"username\": \"" + username + "\", \"password\": \"" + password + "\"}").body();
        Matcher matcher = Pattern.compile("\"accessToken\":\"([^\"]+)\"").matcher(body);
        assertThat(matcher.find()).as(body).isTrue();
        return matcher.group(1);
    }
}
