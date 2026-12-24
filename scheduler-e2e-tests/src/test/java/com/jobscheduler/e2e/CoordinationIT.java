package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.dockerjava.api.DockerClient;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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

/** Concurrency keys and housekeeping with two control planes and several workers, all of them real processes. */
class CoordinationIT {

    private static final String QUICK_DATABASE_TIMEOUT =
            "{\"spring.datasource.hikari.data-source-properties.socketTimeout\": \"1\"}";

    private static final Map<String, String> CONTROL_PLANE = Map.of(
            "SIMULATED_JOBS_ENABLED", "true",
            "JOBSCHEDULER_DISPATCH_POLLINTERVAL", "200ms",
            "JOBSCHEDULER_RECOVERY_POLLINTERVAL", "500ms",
            "JOBSCHEDULER_RECOVERY_WORKERTIMEOUT", "5s",
            "JOBSCHEDULER_RECOVERY_GRACEAFTEROUTAGE", "6s",
            "SPRING_APPLICATION_JSON", QUICK_DATABASE_TIMEOUT);

    private static final Map<String, String> WORKER = Map.of(
            "WORKER_CAPACITY", "3",
            "JOBSCHEDULER_WORKER_LEASEDURATION", "5s",
            "JOBSCHEDULER_WORKER_HEARTBEATINTERVAL", "1s",
            "JOBSCHEDULER_WORKER_DATABASERETRYDELAY", "1s",
            "SPRING_APPLICATION_JSON", QUICK_DATABASE_TIMEOUT);

    /** Pairs of attempts that ran at the same time although their jobs share a key. */
    private static final String OVERLAPS = """
            job_executions a
            JOIN jobs ja ON ja.id = a.job_id
            JOIN job_executions b ON b.id > a.id
            JOIN jobs jb ON jb.id = b.job_id AND jb.concurrency_key = ja.concurrency_key
            WHERE a.started_at < b.finished_at AND b.started_at < a.finished_at""";

    private static Platform platform;
    private static ApplicationProcess first;
    private static ApplicationProcess second;
    private static String admin;

    @BeforeAll
    static void startControlPlanes() throws Exception {
        platform = new Platform();
        first = platform.controlPlane("coordination-control-plane-1", CONTROL_PLANE);
        second = platform.controlPlane("coordination-control-plane-2", CONTROL_PLANE);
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
    }

    @Test
    void jobsWithOneKeyRunOneByOneAndOthersTogether() throws Exception {
        try (ApplicationProcess one = platform.worker("keys-1", WORKER);
                ApplicationProcess two = platform.worker("keys-2", WORKER);
                ApplicationProcess three = platform.worker("keys-3", WORKER)) {
            Platform.awaitReady(one, two, three);
            List<String> sharing = new ArrayList<>();
            List<String> separate = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                // Every third one fails once, so that retries compete for the key as well.
                sharing.add(submit("{\"durationMs\": 300, \"failUntilAttempt\": " + (i % 3 == 0 ? 2 : 1) + "}",
                        "shared"));
            }
            for (int i = 0; i < 6; i++) {
                separate.add(submit("{\"durationMs\": 3000}", "separate-" + i));
            }

            awaitAll(sharing, "SUCCEEDED");
            awaitAll(separate, "SUCCEEDED");

            assertThat(platform.count(OVERLAPS)).isZero();
            assertThat(platform.count("job_executions WHERE job_id IN (" + quoted(sharing) + ")"))
                    .as("four of them twice").isEqualTo(14);
            assertThat(platform.count("job_executions WHERE job_id IN (" + quoted(separate) + ")")).isEqualTo(6);
            assertThat(platform.query("SELECT max(started_at) < min(finished_at) FROM job_executions WHERE job_id IN ("
                    + quoted(separate) + ")")).as("different keys all ran at once").isEqualTo("t");
            assertThat(platform.query("SELECT count(DISTINCT worker_id) > 1 FROM job_executions WHERE job_id IN ("
                    + quoted(sharing) + ")")).as("one key, several workers").isEqualTo("t");
        }
    }

    @Test
    void keyOfAKilledWorkerIsUsedAgainOnlyAfterRecovery() throws Exception {
        try (ApplicationProcess victim = platform.worker("key-victim", WORKER)) {
            Platform.awaitReady(victim);
            String held = submit("{\"durationMs\": 1500}", "k");
            awaitAll(List.of(held), "RUNNING");
            String waiting = submit("{\"durationMs\": 1500}", "k");
            victim.kill();

            try (ApplicationProcess rescuer = platform.worker("key-rescuer", WORKER)) {
                awaitAll(List.of(held, waiting), "SUCCEEDED");
                assertThat(attempts(held)).isEqualTo("LOST,SUCCEEDED");
                assertThat(attempts(waiting)).isEqualTo("SUCCEEDED");
                assertThat(platform.count(OVERLAPS)).isZero();
                assertThat(rescuer.readiness()).isEqualTo(200);
            }
        }
    }

    /** The worker lives on without its database, so the end of its job is only visible in its log. */
    @Test
    void workerWithoutItsDatabaseStopsBeforeTheKeyIsUsedElsewhere() throws Exception {
        try (CuttableConnection connection = new CuttableConnection(platform.database.getHost(),
                platform.database.getMappedPort(5432))) {
            Map<String, String> settings = new HashMap<>(WORKER);
            settings.put("DB_URL", "jdbc:postgresql://127.0.0.1:" + connection.port() + "/"
                    + platform.database.getDatabaseName());
            try (ApplicationProcess cutOff = platform.worker("key-cut-off", settings)) {
                String held = submit("{\"durationMs\": 20000}", "k");
                awaitAll(List.of(held), "RUNNING");
                platform.query("UPDATE jobs SET payload = '{\"durationMs\": 200}'");
                connection.cut();
                try (ApplicationProcess healthy = platform.worker("key-healthy", WORKER)) {
                    String waiting = submit("{\"durationMs\": 200}", "k");
                    awaitAll(List.of(held, waiting), "SUCCEEDED");

                    Matcher stopped = Pattern.compile("\"@timestamp\":\"([^\"]+)\"[^\\n]*its lease could not be renewed")
                            .matcher(Files.readString(cutOff.log()));
                    assertThat(stopped.find()).as("the job was interrupted").isTrue();
                    Instant next = Instant.parse(platform.query("SELECT to_char(min(started_at) AT TIME ZONE 'UTC', "
                            + "'YYYY-MM-DD\"T\"HH24:MI:SS.MS\"Z\"') FROM job_executions WHERE status = 'SUCCEEDED'"));
                    assertThat(Instant.parse(stopped.group(1))).isBefore(next);
                    assertThat(attempts(held)).isEqualTo("LOST,SUCCEEDED");
                    assertThat(healthy.readiness()).isEqualTo(200);
                }
            }
        }
    }

    @Test
    void outageOfRedisNeitherStopsJobsNorRecoversAnyTwice() throws Exception {
        DockerClient docker = DockerClientFactory.instance().client();
        int recoveredBefore = recoveredJobs();
        try (ApplicationProcess victim = platform.worker("redis-victim", WORKER)) {
            Platform.awaitReady(victim);
            List<String> held = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                held.add(submit("{\"durationMs\": 2000}", "key-" + i));
            }
            awaitAll(held, "RUNNING");
            docker.pauseContainerCmd(platform.redis.getContainerId()).exec();
            try {
                victim.kill();
                try (ApplicationProcess rescuer = platform.worker("redis-rescuer", WORKER)) {
                    String during = submit("{\"durationMs\": 100}", "key-0");
                    awaitAll(held, "SUCCEEDED");
                    awaitAll(List.of(during), "SUCCEEDED");
                    for (String job : held) {
                        assertThat(attempts(job)).isEqualTo("LOST,SUCCEEDED");
                    }
                    assertThat(platform.count(OVERLAPS)).isZero();
                    assertThat(recoveredJobs() - recoveredBefore).isEqualTo(3);
                    assertThat(first.readiness()).as("Redis is not needed").isEqualTo(200);
                    assertThat(rescuer.readiness()).isEqualTo(200);
                }
            } finally {
                docker.unpauseContainerCmd(platform.redis.getContainerId()).exec();
            }
            for (ApplicationProcess controlPlane : List.of(first, second)) {
                await().atMost(Duration.ofSeconds(30)).until(() -> Files.readString(controlPlane.log())
                        .contains("Redis is available again, housekeeping uses its lock"));
            }
        }
    }

    private String submit(String payload, String key) throws Exception {
        var response = first.send("POST", "/api/v1/jobs", admin, """
                {"name": "job", "type": "SIMULATED", "payload": %s, "concurrencyKey": "%s",
                 "retry": {"initialDelayMs": 100}}""".formatted(payload, key));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return response.headers().firstValue("Location").orElseThrow().replace("/api/v1/jobs/", "");
    }

    private static void awaitAll(List<String> jobs, String status) {
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(300)).until(() ->
                platform.count("jobs WHERE status = '" + status + "' AND id IN (" + quoted(jobs) + ")")
                        == jobs.size());
    }

    private static String attempts(String job) throws Exception {
        return platform.query("SELECT string_agg(status, ',' ORDER BY attempt) FROM job_executions WHERE job_id = '"
                + job + "'");
    }

    private static int recoveredJobs() throws Exception {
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

    private static String quoted(List<String> ids) {
        return "'" + String.join("','", ids) + "'";
    }
}
