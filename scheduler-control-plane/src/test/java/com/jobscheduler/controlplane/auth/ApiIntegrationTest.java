package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.common.repository.UserRepository;
import com.jobscheduler.common.testsupport.PostgresTestConfiguration;
import com.jobscheduler.common.testsupport.RedisTestConfiguration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Sends requests through the complete security filter chain, with real PostgreSQL and Redis. */
@SpringBootTest
// Printing would put request bodies in the output that a test searches for leaked passwords.
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({PostgresTestConfiguration.class, RedisTestConfiguration.class})
public abstract class ApiIntegrationTest {

    protected static final String PASSWORD = "correct horse battery";

    private static String passwordHash;

    @Autowired
    protected MockMvcTester mvc;

    @Autowired
    protected JsonMapper json;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected UserRepository users;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    TokenService tokens;

    @Autowired
    StringRedisTemplate redis;

    @BeforeEach
    void emptyStores() {
        jdbc.sql("TRUNCATE users, workers CASCADE").update();
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    protected User user(String username, Role role) {
        return users.save(new User(username, username + "@example.com", passwordHash(), role));
    }

    /** Hashing is slow by design, so the shared password is hashed only once. */
    private String passwordHash() {
        if (passwordHash == null) {
            passwordHash = passwordEncoder.encode(PASSWORD);
        }
        return passwordHash;
    }

    protected String token(User user) {
        return tokens.issue(user).accessToken();
    }

    protected MockHttpServletResponse get(String path, String token) {
        var request = mvc.get().uri(path);
        return (token == null ? request : request.header("Authorization", "Bearer " + token))
                .exchange().getResponse();
    }

    protected MockHttpServletResponse post(String path, Map<String, ?> body) {
        return mvc.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)).exchange().getResponse();
    }

    protected MockHttpServletResponse send(HttpMethod method, String path, String token, Object body, String... headers) {
        var request = mvc.method(method).uri(path).header("Authorization", "Bearer " + token);
        for (int i = 0; i < headers.length; i += 2) {
            request = request.header(headers[i], headers[i + 1]);
        }
        if (body != null) {
            request = request.contentType(MediaType.APPLICATION_JSON)
                    .content(body instanceof String text ? text : json.writeValueAsString(body));
        }
        return request.exchange().getResponse();
    }

    MockHttpServletResponse login(String username, String password) {
        return post("/api/v1/auth/login", Map.of("username", username, "password", password));
    }

    protected JsonNode body(MockHttpServletResponse response) throws Exception {
        return json.readTree(response.getContentAsString());
    }

    protected void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        assertThat(body(response).path("code").asString()).isEqualTo(code);
        assertThat(body(response).path("correlationId").asString())
                .isNotBlank().isEqualTo(response.getHeader("X-Correlation-Id"));
    }

    protected static Map<String, Object> with(Map<String, Object> base, Object... entries) {
        Map<String, Object> copy = new HashMap<>(base);
        for (int i = 0; i < entries.length; i += 2) {
            copy.put((String) entries[i], entries[i + 1]);
        }
        return copy;
    }

    protected static <T> List<T> concurrently(int threads, Callable<T> action) throws Exception {
        CyclicBarrier start = new CyclicBarrier(threads);
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return action.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
