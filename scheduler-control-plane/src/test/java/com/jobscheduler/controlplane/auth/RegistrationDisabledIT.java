package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;

/** Set through the environment variable's name, so that the way from there to the answer is tested as well. */
@TestPropertySource(properties = "REGISTRATION_ENABLED=false")
class RegistrationDisabledIT extends ApiIntegrationTest {

    @Test
    void nobodyCanRegister() throws Exception {
        assertProblem(register("asha", Map.of()), 403, "REGISTRATION_DISABLED");
        assertProblem(register("asha", Map.of("role", "ADMIN")), 403, "REGISTRATION_DISABLED");

        assertThat(users.count()).isZero();
        assertThat(redis.keys("jobscheduler:rate-limit:*")).isEmpty();
    }

    @Test
    void aTokenDoesNotHelp() throws Exception {
        String administrator = token(user("root", Role.ADMIN));

        MockHttpServletResponse response = send(HttpMethod.POST, "/api/v1/auth/register", administrator,
                Map.of("username", "asha", "email", "asha@example.com", "password", PASSWORD));

        assertProblem(response, 403, "REGISTRATION_DISABLED");
        assertThat(users.count()).isEqualTo(1);
    }

    @Test
    void theAnswerDoesNotRevealWhetherANameIsTaken() throws Exception {
        user("asha", Role.USER);

        MockHttpServletResponse taken = register("asha", Map.of());
        MockHttpServletResponse free = register("ravi", Map.of());

        assertProblem(taken, 403, "REGISTRATION_DISABLED");
        assertThat(body(taken).path("detail")).isEqualTo(body(free).path("detail"));
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void existingAccountsWorkAsBefore(Role role) throws Exception {
        user("asha", role);

        MockHttpServletResponse login = login("asha", PASSWORD);

        assertThat(login.getStatus()).isEqualTo(200);
        String token = body(login).path("accessToken").asString();
        assertThat(body(get("/api/v1/auth/me", token)).path("role").asString()).isEqualTo(role.name());
        assertThat(get("/api/v1/jobs", token).getStatus()).isEqualTo(200);
        assertThat(get("/api/v1/workers", token).getStatus()).isEqualTo(role == Role.ADMIN ? 200 : 403);
        assertThat(get("/api/v1/jobs", null).getStatus()).isEqualTo(401);
        assertThat(login("asha", "a wrong password").getStatus()).isEqualTo(401);
    }

    private MockHttpServletResponse register(String username, Map<String, Object> more) {
        return post("/api/v1/auth/register", with(more,
                "username", username, "email", username + "@example.com", "password", PASSWORD));
    }
}
