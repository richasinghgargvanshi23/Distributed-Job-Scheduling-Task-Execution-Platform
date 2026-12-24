package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

class JobSubmissionIT extends JobApiTest {

    @Test
    void submitsAJobWithDefaultsAndReadsItBack() throws Exception {
        MockHttpServletResponse response = submit(asha, request(), "X-Correlation-Id", "order-42");

        assertThat(response.getStatus()).isEqualTo(201);
        JsonNode job = body(response);
        assertThat(response.getHeader("Location")).isEqualTo(JOBS + "/" + job.path("id").asString());
        assertThat(job.path("ownerId").asString()).isEqualTo(ashaUser.getId().toString());
        assertThat(job.path("status").asString()).isEqualTo("SCHEDULED");
        assertThat(job.path("priority").asInt()).isEqualTo(5);
        assertThat(job.path("timeoutSeconds").asInt()).isEqualTo(300);
        assertThat(job.path("retry").path("maxAttempts").asInt()).isEqualTo(3);
        assertThat(job.path("payload").path("durationMs").asInt()).isEqualTo(5);
        assertThat(job.path("nextRunAt")).isEqualTo(job.path("createdAt"));
        assertThat(job.path("correlationId").asString()).isEqualTo("order-42");
        assertThat(job(asha, job.path("id").asString())).isEqualTo(job);
    }

    @Test
    void responseHidesInternalFields() throws Exception {
        MockHttpServletResponse response = submit(asha, request(), "Idempotency-Key", "key");

        assertThat(body(response).propertyNames())
                .doesNotContain("requestHash", "dispatchId", "leaseExpiresAt", "deadlineAt", "deletedAt");
        assertThat(response.getContentAsString()).doesNotContainIgnoringCase("password", "$2a$");
    }

    @Test
    void ignoresAnOwnerSentByTheCaller() throws Exception {
        MockHttpServletResponse response =
                submit(ravi, with(request(), "ownerId", ashaUser.getId(), "status", "SUCCEEDED"));

        assertThat(body(response).path("ownerId").asString()).isNotEqualTo(ashaUser.getId().toString());
        assertThat(body(response).path("status").asString()).isEqualTo("SCHEDULED");
        assertThat(ids(get(JOBS, asha))).isEmpty();
    }

    @Test
    void storesEverySetting() throws Exception {
        Instant runAt = Instant.now().plus(Duration.ofDays(2)).truncatedTo(ChronoUnit.MILLIS);
        JsonNode job = body(submit(asha, with(request(), "priority", 9, "runAt", runAt, "timeoutSeconds", 12,
                "retry", Map.of("maxAttempts", 7, "initialDelayMs", 10, "multiplier", 1.5, "maxDelayMs", 20),
                "concurrencyKey", "reports")));

        assertThat(job.path("priority").asInt()).isEqualTo(9);
        assertThat(Instant.parse(job.path("nextRunAt").asString())).isEqualTo(runAt);
        assertThat(job.path("timeoutSeconds").asInt()).isEqualTo(12);
        assertThat(job.path("retry")).isEqualTo(json.readTree(
                "{\"maxAttempts\":7,\"initialDelayMs\":10,\"multiplier\":1.50,\"maxDelayMs\":20}"));
        assertThat(job.path("attemptLimit").asInt()).isEqualTo(7);
        assertThat(job.path("concurrencyKey").asString()).isEqualTo("reports");
    }

    @Test
    void delaysAJobRelativeToNow() throws Exception {
        JsonNode job = body(submit(asha, request("delaySeconds", 600)));

        assertThat(Instant.parse(job.path("nextRunAt").asString())).isCloseTo(
                Instant.parse(job.path("createdAt").asString()).plusSeconds(600), within(1, ChronoUnit.SECONDS));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            name           | null                      | name
            name           | "  "                      | name
            name           | "a\\u0000b"               | name
            name           | "\\ud800"                 | name
            type           | null                      | type
            type           | "SHELL_COMMAND"           | type
            payload        | null                      | payload
            payload        | "text"                    | payload
            payload        | {}                        | payload.durationMs
            payload        | {"durationMs": 5, "x": 1} | payload.x
            priority       | 10                        | priority
            priority       | -1                        | priority
            priority       | "high"                    | priority
            delaySeconds   | -1                        | delaySeconds
            runAt          | "tomorrow"                | runAt
            runAt          | "2099-01-01T00:00:00Z"    | runAt
            runAt          | "-100000-01-01T00:00:00Z" | runAt
            timeoutSeconds | 0                         | timeoutSeconds
            timeoutSeconds | 901                       | timeoutSeconds
            retry          | {"maxAttempts": 0}        | retry.maxAttempts
            retry          | {"maxAttempts": 21}       | retry.maxAttempts
            retry          | {"multiplier": 0.5}       | retry.multiplier
            retry          | {"multiplier": 1.234}     | retry.multiplier
            retry          | {"initialDelayMs": 9, "maxDelayMs": 8} | retry.maxDelayMs
            concurrencyKey | ""                        | concurrencyKey
            """)
    void rejectsInvalidFields(String field, String value, String reported) throws Exception {
        // Built as text, because a JSON library would repair the invalid Unicode before sending it.
        Map<String, String> fields = new HashMap<>(Map.of(
                "name", "\"job\"", "type", "\"SIMULATED\"", "payload", "{\"durationMs\": 5}"));
        fields.put(field, value);
        String request = fields.entrySet().stream()
                .map(entry -> "\"" + entry.getKey() + "\": " + entry.getValue())
                .collect(Collectors.joining(", ", "{", "}"));

        MockHttpServletResponse response = submit(asha, request);

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(body(response).path("errors").valueStream().map(error -> error.path("field").asString()))
                .containsOnly(reported);
        assertThat(jobCount()).isZero();
    }

    @Test
    void rejectsARunTimeGivenTwice() throws Exception {
        assertProblem(submit(asha, with(request(), "runAt", Instant.now(), "delaySeconds", 5)),
                400, "VALIDATION_FAILED");
    }

    @Test
    void rejectsLargeAndDeeplyNestedInput() throws Exception {
        Map<String, Object> http = with(request(), "type", "HTTP_REQUEST");
        assertProblem(submit(asha, with(http, "payload",
                Map.of("method", "POST", "url", "https://example.com", "body", "x".repeat(70_000)))),
                413, "PAYLOAD_TOO_LARGE");
        assertProblem(submit(asha, with(http, "name", "x".repeat(400_000))), 413, "PAYLOAD_TOO_LARGE");
        assertProblem(submit(asha, "{\"payload\": " + "[".repeat(100) + "]".repeat(100) + "}"),
                413, "PAYLOAD_TOO_LARGE");
        assertThat(jobCount()).isZero();
    }

    @Test
    void concurrentSubmissionsWithOneKeyCreateOneJob() throws Exception {
        checkConcurrentSubmissionsWithOneKeyCreateOneJob();
    }

    @Test
    void reusedKeyWithDifferentContentIsRejected() throws Exception {
        checkReusedKeyWithDifferentContentIsRejected();
    }

    @Test
    void repetitionIgnoresFieldOrderAndStatedDefaults() throws Exception {
        MockHttpServletResponse first = submit(asha,
                "{\"name\":\"n\",\"type\":\"DATA_PROCESSING\",\"payload\":{\"records\":1,\"seed\":2}}",
                "Idempotency-Key", "key");
        MockHttpServletResponse second = submit(asha,
                "{\"payload\":{\"seed\":2,\"records\":1},\"priority\":5,\"type\":\"DATA_PROCESSING\",\"name\":\"n\"}",
                "Idempotency-Key", "key");

        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(id(second)).isEqualTo(id(first));
        assertThat(second.getHeader("Location")).isEqualTo(first.getHeader("Location"));
    }

    @Test
    void keysAreSeparateForEachOwner() throws Exception {
        MockHttpServletResponse first = submit(asha, request(), "Idempotency-Key", "key");
        MockHttpServletResponse second = submit(ravi, request("priority", 9), "Idempotency-Key", "key");

        assertThat(second.getStatus()).isEqualTo(201);
        assertThat(id(second)).isNotEqualTo(id(first));
    }

    @Test
    void repetitionReturnsTheJobAsItIsNow() throws Exception {
        String id = id(submit(asha, request(), "Idempotency-Key", "key"));
        cancel(asha, id);

        MockHttpServletResponse repeated = submit(asha, request(), "Idempotency-Key", "key");

        assertThat(repeated.getStatus()).isEqualTo(200);
        assertThat(body(repeated).path("status").asString()).isEqualTo("CANCELLED");
    }

    @Test
    void deletingAJobReleasesItsKey() throws Exception {
        String id = id(submit(asha, request(), "Idempotency-Key", "key"));
        cancel(asha, id);
        delete(asha, id);

        MockHttpServletResponse again = submit(asha, request(), "Idempotency-Key", "key");

        assertThat(again.getStatus()).isEqualTo(201);
        assertThat(UUID.fromString(id(again))).isNotEqualTo(UUID.fromString(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"has space", "tab\t", "ünïcode"})
    void rejectsAnInvalidKey(String key) throws Exception {
        MockHttpServletResponse response = submit(asha, request(), "Idempotency-Key", key);

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(body(response).path("errors").path(0).path("field").asString()).isEqualTo("Idempotency-Key");
    }
}
