package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Real connections to a real server: 127.0.0.1 plays the trusted proxy, and ::1 is someone who connects directly. The
 * variable's name is used, so that the way from there to the limits is tested as well.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.server.port=0", "TRUSTED_PROXY=127.0.0.1"})
class TrustedProxyIT extends ApiIntegrationTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String PROXY = "127.0.0.1";
    private static final String DIRECT = "[::1]";
    private static final String DIRECT_KEY = "0:0:0:0:0:0:0:0/64";
    private static final String WRONG = "wrong password here";
    private static final String VISITOR_A = "203.0.113.9";
    private static final String VISITOR_B = "198.51.100.7";

    @LocalServerPort
    private int port;

    @Test
    void aBlockedVisitorDoesNotBlockAnotherOneFromTheSameAccount() throws Exception {
        user("root", Role.ADMIN);
        for (int i = 0; i < 5; i++) {
            assertThat(loginFrom(PROXY, WRONG, VISITOR_A).statusCode()).isEqualTo(401);
        }

        HttpResponse<String> blocked = loginFrom(PROXY, PASSWORD, VISITOR_A);
        assertThat(blocked.statusCode()).isEqualTo(429);
        assertThat(blocked.body()).contains("RATE_LIMITED");
        assertThat(blocked.headers().firstValue("Retry-After")).isPresent();

        assertThat(loginFrom(PROXY, PASSWORD, VISITOR_B).statusCode()).isEqualTo(200);
        assertThat(loginFrom(PROXY, PASSWORD, VISITOR_A).statusCode()).as("B's success does not help A").isEqualTo(429);
    }

    @Test
    void aForgedHeaderDoesNotHelpSomeoneWhoConnectsDirectly() throws Exception {
        user("root", Role.ADMIN);
        for (int i = 0; i < 5; i++) {
            assertThat(loginFrom(DIRECT, WRONG, "203.0.113." + i).statusCode()).isEqualTo(401);
        }

        assertThat(loginFrom(DIRECT, PASSWORD, "203.0.113.200").statusCode()).isEqualTo(429);
        assertThat(countedAddress()).isEqualTo(DIRECT_KEY);
        assertThat(loginFrom(PROXY, PASSWORD, "203.0.113.1").statusCode())
                .as("nor can it block the visitor it names").isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource({
        "203.0.113.9,          203.0.113.9",
        "::ffff:203.0.113.9,   203.0.113.9",
        "::ffff:cb00:7109,     203.0.113.9",
        "2001:db8:1:2:3:4:5:6, 2001:db8:1:2:0:0:0:0/64",
        "2001:DB8:1:2::9,      2001:db8:1:2:0:0:0:0/64"})
    void countsForTheVisitorThatTheProxyNames(String header, String counted) throws Exception {
        loginFrom(PROXY, WRONG, header);

        assertThat(countedAddress()).isEqualTo(counted);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "localhost", "abc", "1234", "999.1.1.1", "203.0.113.9, 198.51.100.7", "203.0.113.9:443",
        "1:2", ":::", "2001:db8::1::2", "2001:db8:1:2:3:4:5:6:7", "2001:db8::xyz", "[2001:db8::1]", "::ffff:999.1.1.1",
        "fe80::1%eth0"})
    void countsForTheProxyIfTheHeaderIsMalformed(String header) throws Exception {
        loginFrom(PROXY, WRONG, header);

        assertThat(countedAddress()).isEqualTo(PROXY);
    }

    @Test
    void countsForTheProxyIfTheHeaderIsMissingOrRepeated() throws Exception {
        loginFrom(PROXY, WRONG);
        assertThat(countedAddress()).isEqualTo(PROXY);

        loginFrom(PROXY, WRONG, VISITOR_A, VISITOR_B);
        loginFrom(PROXY, WRONG, VISITOR_A, VISITOR_A);
        assertThat(countedAddress()).isEqualTo(PROXY);
        assertThat(redis.opsForValue().get("jobscheduler:rate-limit:login:" + PROXY)).isEqualTo("3");
    }

    @Test
    void registrationsAreCountedForTheVisitorToo() throws Exception {
        postFrom(PROXY, "register",
                Map.of("username", "asha", "email", "asha@example.com", "password", PASSWORD), VISITOR_A);

        assertThat(redis.keys("jobscheduler:rate-limit:register:*"))
                .containsExactly("jobscheduler:rate-limit:register:" + VISITOR_A);
    }

    /** The only address that logins of "root" were counted for. */
    private String countedAddress() {
        String start = "jobscheduler:rate-limit:login:";
        String end = ":root";
        assertThat(redis.keys(start + "*" + end)).hasSize(1);
        String key = redis.keys(start + "*" + end).iterator().next();
        return key.substring(start.length(), key.length() - end.length());
    }

    private HttpResponse<String> loginFrom(String host, String password, String... visitor) throws Exception {
        return postFrom(host, "login", Map.of("username", "root", "password", password), visitor);
    }

    private HttpResponse<String> postFrom(String host, String action, Map<String, ?> body, String... visitor)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://" + host + ":" + port + "/api/v1/auth/" + action))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        for (String value : visitor) {
            request.header("CF-Connecting-IP", value);
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
