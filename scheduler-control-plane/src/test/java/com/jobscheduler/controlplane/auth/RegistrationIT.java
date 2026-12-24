package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

class RegistrationIT extends ApiIntegrationTest {

    @Test
    void createsAUserAndStoresOnlyAHash() throws Exception {
        MockHttpServletResponse response = register("asha", "asha@example.com", PASSWORD);

        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(body(response).propertyNames())
                .containsExactlyInAnyOrder("id", "username", "email", "role", "createdAt");
        String stored = users.findByUsername("asha").orElseThrow().getPasswordHash();
        assertThat(stored).startsWith("$2a$12$").doesNotContain(PASSWORD);
        assertThat(passwordEncoder.matches(PASSWORD, stored)).isTrue();
    }

    @Test
    void ignoresARoleSentByTheCaller() throws Exception {
        MockHttpServletResponse response = post("/api/v1/auth/register", Map.of("username", "mallory",
                "email", "mallory@example.com", "password", PASSWORD, "role", "ADMIN"));

        assertThat(body(response).path("role").asString()).isEqualTo("USER");
        assertThat(users.findByUsername("mallory").orElseThrow().getRole()).isEqualTo(Role.USER);
    }

    @Test
    void doesNotRevealWhetherUsernameOrEmailIsTaken() throws Exception {
        user("asha", Role.USER);

        MockHttpServletResponse sameName = register("ASHA", "new@example.com", PASSWORD);
        MockHttpServletResponse sameEmail = register("newname", "ASHA@example.com", PASSWORD);

        assertProblem(sameName, 409, "ACCOUNT_EXISTS");
        assertProblem(sameEmail, 409, "ACCOUNT_EXISTS");
        assertThat(body(sameName).path("detail")).isEqualTo(body(sameEmail).path("detail"));
    }

    @Test
    void concurrentRegistrationsOfOneNameCreateOneUser() throws Exception {
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(6)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                String email = "user" + i + "@example.com";
                futures.add(executor.submit(() -> register("asha", email, PASSWORD).getStatus()));
            }
            for (Future<Integer> future : futures) {
                statuses.add(future.get());
            }
        }

        assertThat(statuses).containsOnlyOnce(201).containsOnly(201, 409);
        assertThat(users.count()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ab            | a@example.com | correct horse battery | username
            has space     | a@example.com | correct horse battery | username
            <script>      | a@example.com | correct horse battery | username
            asha          | not-an-email  | correct horse battery | email
            asha          |               | correct horse battery | email
            asha          | a@example.com | short                 | password
            asha          | a@example.com |                       | password
            """)
    void rejectsInvalidInput(String username, String email, String password, String field) throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("username", username);
        request.put("email", email);
        request.put("password", password);

        MockHttpServletResponse response = post("/api/v1/auth/register", request);

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(body(response).path("errors")).isNotEmpty()
                .allMatch(error -> error.path("field").asString().equals(field));
        assertThat(users.count()).isZero();
    }

    @Test
    void rejectsPasswordsThatBcryptWouldTruncateWithoutEchoingThem() throws Exception {
        String password = "ü".repeat(40);

        MockHttpServletResponse response = register("asha", "asha@example.com", password);

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(response.getContentAsString()).contains("72 bytes").doesNotContain("üü");
    }

    @Test
    void rejectsMalformedJsonWithoutInternalDetails() throws Exception {
        MockHttpServletResponse response = mvc.post().uri("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content("{\"username\": ").exchange().getResponse();

        assertProblem(response, 400, "BAD_REQUEST");
        assertThat(response.getContentAsString()).doesNotContainIgnoringCase("jackson", "exception");
    }

    @Test
    void limitsRegistrationsFromOneAddress() throws Exception {
        for (int i = 0; i < 20; i++) {
            redis.opsForValue().increment("jobscheduler:rate-limit:register:127.0.0.1");
        }
        redis.expire("jobscheduler:rate-limit:register:127.0.0.1", Duration.ofMinutes(1));

        assertProblem(register("asha", "asha@example.com", PASSWORD), 429, "RATE_LIMITED");
    }

    private MockHttpServletResponse register(String username, String email, String password) {
        return post("/api/v1/auth/register", Map.of("username", username, "email", email, "password", password));
    }
}
