package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.dockerjava.api.DockerClient;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

/** Two control planes recover the jobs of workers that are killed or lose touch. All of them are real processes. */
class WorkerFailureIT {

    private static final Map<String, String> CONTROL_PLANE = Map.of(
            "SIMULATED_JOBS_ENABLED", "true",
            "JOBSCHEDULER_RECOVERY_POLLINTERVAL", "500ms",
            "JOBSCHEDULER_RECOVERY_WORKERTIMEOUT", "5s",
            "JOBSCHEDULER_RECOVERY_GRACEAFTEROUTAGE", "6s",
            // A frozen database is then noticed as quickly, in proportion to the lease, as with the real settings.
            "SPRING_APPLICATION_JSON",
            "{\"spring.datasource.hikari.data-source-properties.socketTimeout\": \"1\"}");

    private static final Map<String, String> WORKER = Map.of(
            "WORKER_CAPACITY", "3",
            "JOBSCHEDULER_WORKER_LEASEDURATION", "5s",
            "JOBSCHEDULER_WORKER_HEARTBEATINTERVAL", "1s",
            "JOBSCHEDULER_WORKER_DATABASERETRYDELAY", "1s",
            "SPRING_APPLICATION_JSON",
            "{\"spring.datasource.hikari.data-source-properties.socketTimeout\": \"1\"}");

    private static Platform platform;
    private static ApplicationProcess first;
    private static ApplicationProcess second;
    private static String admin;
    private int recoveredBefore;

    @BeforeAll
    static void startControlPlanes() throws Exception {
        platform = new Platform();
        first = platform.controlPlane("recovery-control-plane-1", CONTROL_PLANE);
        second = platform.controlPlane("recovery-control-plane-2", CONTROL_PLANE);
        Platform.awaitReady(first, second);
        String body = first.post("/api/v1/auth/login", "{\"username\": \"" + Platform.ADMIN
                + "\", \"password\": \"" + platform.adminPassword + "\"}").body();
        Matcher matcher = Pattern.compile("\"accessToken\":\"([^\"]+)\"").matcher(body);
        assertThat(matcher.find()).as(body).isTrue();
        admin = matcher.group(1);
    }

    @AfterAll
    static void stopEverything() {
        first.close();
        second.close();
        platform.close();
    }

    @BeforeEach
    void forgetEarlierJobsAndWorkers() throws Exception {
        platform.query("TRUNCATE jobs, workers CASCADE");
        recoveredBefore = recoveredJobs();
    }

    @Test
    void jobsOfAKilledWorkerAreFinishedByAnotherOrBecomeDeadLetters() throws Exception {
        try (ApplicationProcess victim = platform.worker("victim", WORKER)) {
            Platform.awaitReady(victim);
            String one = submit("{\"durationMs\": 6000}", 3, 300);
            String two = submit("{\"durationMs\": 6000}", 3, 300);
            String lastChance = submit("{\"durationMs\": 6000}", 1, 300);
            await().atMost(Duration.ofSeconds(20)).until(() -> platform.count("jobs WHERE status = 'RUNNING'") == 3);
            String victimId = platform.query("SELECT id FROM workers");

            victim.kill();

            try (ApplicationProcess rescuer = platform.worker("rescuer", WORKER)) {
                awaitStatus(lastChance, "DEAD");
                awaitStatus(one, "SUCCEEDED");
                awaitStatus(two, "SUCCEEDED");
                assertThat(attempts(one)).isEqualTo("LOST,SUCCEEDED");
                assertThat(attempts(two)).isEqualTo("LOST,SUCCEEDED");
                assertThat(platform.count("job_executions WHERE status = 'LOST' AND worker_id = '" + victimId + "'"))
                        .isEqualTo(3);
                assertThat(platform.count("job_executions WHERE worker_id = '" + victimId + "'")).isEqualTo(3);
                assertThat(first.get("/api/v1/workers/" + victimId, admin).body())
                        .contains("\"status\":\"DEAD\"", "\"runningJobs\":0");
                assertThat(recoveredJobs() - recoveredBefore).as("by both control planes together").isEqualTo(3);
                assertThat(platform.count("workers WHERE status = 'ACTIVE'")).isEqualTo(1);

                assertThat(second.get("/api/v1/dead-letters?reason=ATTEMPTS_EXHAUSTED&jobId=" + lastChance, admin)
                        .body()).contains("\"totalItems\":1", "The worker stopped responding");
                String letter = platform.query("SELECT id FROM dead_letters");
                assertThat(second.send("POST", "/api/v1/dead-letters/" + letter + "/requeue", admin, "")
                        .statusCode()).isEqualTo(200);
                awaitStatus(lastChance, "SUCCEEDED");
                assertThat(attempts(lastChance)).isEqualTo("LOST,SUCCEEDED");
                await().atMost(Duration.ofSeconds(10)).until(() -> platform.messages() == 0);
                assertThat(platform.query("SELECT resolution FROM dead_letters")).isEqualTo("REQUEUED");
                assertThat(rescuer.readiness()).isEqualTo(200);
            }
        }
    }

    /** The worker goes on executing without its database, and reports when somebody else has long finished the job. */
    @Test
    void workerThatLostTouchCannotOverwriteTheNewerResult() throws Exception {
        try (CuttableConnection connection = new CuttableConnection(platform.database.getHost(),
                platform.database.getMappedPort(5432))) {
            Map<String, String> settings = new HashMap<>(WORKER);
            settings.put("DB_URL", "jdbc:postgresql://127.0.0.1:" + connection.port() + "/"
                    + platform.database.getDatabaseName());
            try (ApplicationProcess stale = platform.worker("stale", settings)) {
                String job = submit("{\"durationMs\": 4000}", 3, 300);
                awaitStatus(job, "RUNNING");
                connection.cut();
                String staleId = platform.query("SELECT id FROM workers");
                try (ApplicationProcess healthy = platform.worker("healthy", WORKER)) {
                    awaitStatus(job, "SUCCEEDED");
                    await().atMost(Duration.ofSeconds(20)).until(() -> workerStatus(staleId).equals("DEAD"));
                    String result = platform.query("SELECT jobs FROM jobs");

                    connection.restore();

                    await().atMost(Duration.ofSeconds(30)).until(() ->
                            Files.readString(stale.log()).contains("Discarded the outcome SUCCEEDED"));
                    assertThat(platform.query("SELECT jobs FROM jobs")).isEqualTo(result);
                    assertThat(attempts(job)).isEqualTo("LOST,SUCCEEDED");
                    assertThat(platform.query("SELECT count(DISTINCT worker_id) FROM job_executions")).isEqualTo("2");
                    await().atMost(Duration.ofSeconds(20)).until(() -> workerStatus(staleId).equals("ACTIVE"));
                    Platform.awaitReady(stale, healthy);
                }
            }
        }
    }

    @Test
    void jobThatTimesOutIsRepeatedAndThenBecomesADeadLetter() throws Exception {
        try (ApplicationProcess worker = platform.worker("timing-out", WORKER)) {
            Platform.awaitReady(worker);
            String slow = submit("{\"durationMs\": 60000}", 2, 1);

            awaitStatus(slow, "DEAD");

            assertThat(attempts(slow)).isEqualTo("TIMED_OUT,TIMED_OUT");
            assertThat(first.get("/api/v1/jobs/" + slow, admin).body())
                    .contains("The job did not finish within 1 seconds");
            assertThat(platform.count("dead_letters WHERE reason = 'ATTEMPTS_EXHAUSTED'")).isEqualTo(1);
            String next = submit("{\"durationMs\": 10}", 1, 1);
            awaitStatus(next, "SUCCEEDED");
            assertThat(worker.metrics()).contains("outcome=\"timed_out\"");
        }
    }

    @Test
    void recoveryGoesOnWithoutTheBrokerAndWithoutOneOfTheControlPlanes() throws Exception {
        try (ApplicationProcess victim = platform.worker("victim-during-outage", WORKER)) {
            Platform.awaitReady(victim);
            String job = submit("{\"durationMs\": 5000}", 3, 300);
            awaitStatus(job, "RUNNING");
            Platform.output(platform.broker, "rabbitmqctl", "stop_app");
            second.kill();
            victim.kill();

            await().atMost(Duration.ofSeconds(30)).until(() -> attempts(job).equals("LOST"));
            assertThat(platform.count("workers WHERE status = 'DEAD'")).isEqualTo(1);
            assertThat(platform.count("jobs WHERE status = 'RUNNING'")).isZero();
            Platform.output(platform.broker, "rabbitmqctl", "start_app");

            try (ApplicationProcess rescuer = platform.worker("rescuer-after-outage", WORKER)) {
                awaitStatus(job, "SUCCEEDED");
                assertThat(attempts(job)).isEqualTo("LOST,SUCCEEDED");
                assertThat(rescuer.readiness()).isEqualTo(200);
            }
        } finally {
            second = platform.controlPlane("recovery-control-plane-3", CONTROL_PLANE);
            Platform.awaitReady(second);
        }
    }

    @Test
    void databaseOutageLongerThanTheLeaseCostsOnlyTheKilledWorkerItsJobs() throws Exception {
        try (ApplicationProcess victim = platform.worker("victim-of-both", WORKER);
                ApplicationProcess survivor = platform.worker("survivor", WORKER)) {
            Platform.awaitReady(victim, survivor);
            // Six slots, so both workers get some of them.
            for (int i = 0; i < 6; i++) {
                submit("{\"durationMs\": 25000}", 3, 300);
            }
            await().atMost(Duration.ofSeconds(20)).until(() -> platform.count("jobs WHERE status = 'RUNNING'") == 6);
            String survivorId = survivorId(survivor);

            DockerClient docker = DockerClientFactory.instance().client();
            docker.pauseContainerCmd(platform.database.getContainerId()).exec();
            try {
                victim.kill();
                await().pollDelay(Duration.ofSeconds(9)).until(() -> true);
            } finally {
                docker.unpauseContainerCmd(platform.database.getContainerId()).exec();
            }

            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500)).until(() ->
                    platform.count("jobs WHERE status = 'SUCCEEDED'") == 6);
            assertThat(platform.count("job_executions WHERE status = 'LOST'")).isEqualTo(3);
            assertThat(platform.count("job_executions WHERE worker_id = '" + survivorId + "'")).isEqualTo(6);
            assertThat(platform.count("job_executions WHERE status = 'SUCCEEDED' AND worker_id = '" + survivorId
                    + "'")).as("the survivor kept its jobs and took over the others").isEqualTo(6);
            assertThat(recoveredJobs() - recoveredBefore).isEqualTo(3);
        }
    }

    private String workerStatus(String id) throws Exception {
        return platform.query("SELECT status FROM workers WHERE id = '" + id + "'");
    }

    private String survivorId(ApplicationProcess survivor) throws Exception {
        Matcher matcher = Pattern.compile("Worker ([0-9a-f-]{36}) started").matcher(
                Files.readString(survivor.log()));
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }

    private String submit(String payload, int maxAttempts, int timeoutSeconds) throws Exception {
        var response = first.send("POST", "/api/v1/jobs", admin, """
                {"name": "job", "type": "SIMULATED", "payload": %s, "timeoutSeconds": %d,
                 "retry": {"maxAttempts": %d, "initialDelayMs": 100}}"""
                .formatted(payload, timeoutSeconds, maxAttempts));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return response.headers().firstValue("Location").orElseThrow().replace("/api/v1/jobs/", "");
    }

    private void awaitStatus(String job, String status) {
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(300)).until(() ->
                platform.query("SELECT status FROM jobs WHERE id = '" + job + "'").equals(status));
    }

    private String attempts(String job) throws Exception {
        return platform.query("SELECT string_agg(status, ',' ORDER BY attempt) FROM job_executions WHERE job_id = '"
                + job + "'");
    }

    private int recoveredJobs() throws Exception {
        int total = 0;
        for (ApplicationProcess controlPlane : List.of(first, second)) {
            Matcher matcher = Pattern.compile("jobscheduler_jobs_recovered_total\\{[^}]*} ([0-9.]+)")
                    .matcher(controlPlane.metrics());
            while (matcher.find()) {
                total += (int) Double.parseDouble(matcher.group(1));
            }
        }
        return total;
    }
}
