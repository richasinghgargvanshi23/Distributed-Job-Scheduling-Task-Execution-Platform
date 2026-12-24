package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DispatchIT {

    private static final int JOBS = 8000;

    private static final String PUBLISHED = "jobs WHERE status = 'QUEUED' AND published_at IS NOT NULL";

    @Test
    void killedDispatchersLoseNoJob() throws Exception {
        Map<String, String> settings = Map.of("JOBSCHEDULER_DISPATCH_MAXQUEUED", String.valueOf(JOBS));
        try (Platform platform = new Platform()) {
            try (ApplicationProcess first = platform.controlPlane("dispatcher-1", settings);
                    ApplicationProcess second = platform.controlPlane("dispatcher-2", settings)) {
                Platform.awaitReady(first, second);
                platform.query("""
                        INSERT INTO jobs (id, owner_id, name, type, payload, status, next_run_at, attempt_limit,
                                          correlation_id)
                        SELECT uuidv7(), users.id, 'job', 'DATA_PROCESSING', '{"records": 1, "seed": 1}',
                               'SCHEDULED', now(), 3, 'c'
                        FROM users, generate_series(1, %d)""".formatted(JOBS));
                await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50))
                        .until(() -> platform.count(PUBLISHED) > 0);
                first.kill();
                second.kill();
            }
            assertThat(platform.count(PUBLISHED)).as("killed in the middle of the work").isBetween(1, JOBS - 1);

            try (ApplicationProcess third = platform.controlPlane("dispatcher-3", settings)) {
                Platform.awaitReady(third);
                await().atMost(Duration.ofSeconds(90)).until(() -> platform.count(PUBLISHED) == JOBS);
                // The broker's statistics follow its confirms with a short delay. A lost message would never appear.
                await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(platform.messages())
                        .as("duplicates are allowed, losses are not").isGreaterThanOrEqualTo(JOBS));
                assertThat(third.metrics())
                        .containsPattern("jobscheduler_dispatch_messages_total\\{outcome=\"confirmed\"} [1-9]");
            }
        }
    }
}
