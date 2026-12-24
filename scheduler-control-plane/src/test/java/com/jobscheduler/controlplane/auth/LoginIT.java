package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

@ExtendWith(OutputCaptureExtension.class)
class LoginIT extends ApiIntegrationTest {

    @Test
    void returnsATokenThatIdentifiesTheUser() throws Exception {
        User asha = user("asha", Role.USER);

        MockHttpServletResponse response = login("ASHA", PASSWORD);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(body(response).propertyNames()).containsExactlyInAnyOrder("accessToken", "tokenType", "expiresAt");
        assertThat(Instant.parse(body(response).path("expiresAt").asString()))
                .isBetween(Instant.now().plus(Duration.ofMinutes(29)), Instant.now().plus(Duration.ofMinutes(31)));
        MockHttpServletResponse me = get("/api/v1/auth/me", body(response).path("accessToken").asString());
        assertThat(body(me).path("id").asString()).isEqualTo(asha.getId().toString());
        assertThat(me.getContentAsString()).doesNotContainIgnoringCase("hash", "$2a$");
    }

    @Test
    void wrongPasswordUnknownUserAndDisabledUserLookTheSame() throws Exception {
        user("asha", Role.USER);
        user("disabled", Role.USER);
        jdbc.sql("UPDATE users SET enabled = false WHERE username = 'disabled'").update();

        MockHttpServletResponse wrongPassword = login("asha", "wrong password here");
        MockHttpServletResponse unknownUser = login("nobody", PASSWORD);
        MockHttpServletResponse disabledUser = login("disabled", PASSWORD);

        for (MockHttpServletResponse response : new MockHttpServletResponse[] {
                wrongPassword, unknownUser, disabledUser}) {
            assertProblem(response, 401, "INVALID_CREDENTIALS");
            assertThat(body(response).path("detail")).isEqualTo(body(wrongPassword).path("detail"));
            assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
        }
    }

    @Test
    void rejectsLoginInputThatIsNotAUsername() throws Exception {
        assertProblem(login("asha' OR '1'='1", PASSWORD), 400, "VALIDATION_FAILED");
        assertProblem(login("asha\u0000", PASSWORD), 400, "VALIDATION_FAILED");
    }

    @Test
    void blocksAnAccountAfterRepeatedFailuresEvenWithTheRightPassword() throws Exception {
        user("asha", Role.USER);
        user("ravi", Role.USER);
        for (int i = 0; i < 5; i++) {
            assertThat(login(i % 2 == 0 ? "asha" : "ASHA", "wrong password here").getStatus()).isEqualTo(401);
        }

        MockHttpServletResponse blocked = login("asha", PASSWORD);

        assertProblem(blocked, 429, "RATE_LIMITED");
        assertThat(Integer.parseInt(blocked.getHeader("Retry-After"))).isBetween(1, 900);
        assertThat(login("ravi", PASSWORD).getStatus()).as("other accounts still work").isEqualTo(200);
    }

    @Test
    void cannotAvoidTheLimitWithAForgedForwardingHeader() throws Exception {
        user("asha", Role.USER);
        for (int i = 0; i < 5; i++) {
            login("asha", "wrong password here");
        }

        MockHttpServletResponse response = mvc.post().uri("/api/v1/auth/login")
                .header("X-Forwarded-For", "203.0.113.9").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", "asha", "password", PASSWORD)))
                .exchange().getResponse();

        assertProblem(response, 429, "RATE_LIMITED");
    }

    @Test
    void successfulLoginClearsEarlierFailures() {
        user("asha", Role.USER);
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < 4; i++) {
                assertThat(login("asha", "wrong password here").getStatus()).isEqualTo(401);
            }
            assertThat(login("asha", PASSWORD).getStatus()).isEqualTo(200);
        }
    }

    @Test
    void neverLogsCredentialsOrTokens(CapturedOutput output) throws Exception {
        user("asha", Role.USER);
        String token = body(login("asha", PASSWORD)).path("accessToken").asString();
        login("asha", "wrong password here");
        get("/api/v1/auth/me", token + "x");

        assertThat(output.getAll()).contains("Rejected login")
                .doesNotContain(PASSWORD, "wrong password here", token, "$2a$");
    }
}
