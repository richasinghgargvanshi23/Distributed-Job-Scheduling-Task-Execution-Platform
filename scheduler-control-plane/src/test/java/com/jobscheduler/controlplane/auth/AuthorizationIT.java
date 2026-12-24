package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Import(AuthorizationIT.FailingController.class)
class AuthorizationIT extends ApiIntegrationTest {

    @RestController
    static class FailingController {

        @GetMapping("/api/v1/test-only/failure")
        void fail() {
            throw new IllegalStateException("secret internal detail");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/queues", "/api/v1/stats"})
    void administrationRequiresTheAdminRole(String path) throws Exception {
        assertProblem(get(path, null), 401, "AUTHENTICATION_REQUIRED");
        assertProblem(get(path, token(user("asha", Role.USER))), 403, "ACCESS_DENIED");
    }

    @Test
    void administratorsGetTheStatisticsOfWhateverIsReachable() throws Exception {
        String admin = token(user("root", Role.ADMIN));
        assertThat(get("/api/v1/stats", admin).getStatus()).isEqualTo(200);
        // This test runs without a broker.
        assertProblem(get("/api/v1/queues", admin), 503, "SERVICE_UNAVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/jobs", "/api/v1/schedules", "/api/v1/anything-new", "/api/v1/auth/register"})
    void everythingElseInTheApiRequiresAToken(String path) throws Exception {
        assertProblem(get(path, null), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    void pathsOutsideTheApiAreDenied() throws Exception {
        assertProblem(get("/internal", null), 401, "AUTHENTICATION_REQUIRED");
        assertProblem(get("/internal", token(user("root", Role.ADMIN))), 403, "ACCESS_DENIED");
    }

    @Test
    void unexpectedErrorsDoNotExposeDetails() throws Exception {
        MockHttpServletResponse response = get("/api/v1/test-only/failure", token(user("asha", Role.USER)));

        assertProblem(response, 500, "INTERNAL_ERROR");
        assertThat(response.getContentAsString()).doesNotContain("secret internal detail", "IllegalState");
    }

    @Test
    void createsNoSession() {
        MockHttpServletResponse response = get("/api/v1/auth/me", token(user("asha", Role.USER)));

        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }
}
