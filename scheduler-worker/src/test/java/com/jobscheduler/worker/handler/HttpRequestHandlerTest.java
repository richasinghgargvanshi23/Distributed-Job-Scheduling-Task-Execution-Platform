package com.jobscheduler.worker.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.jobscheduler.common.payload.HttpRequestPayload;
import com.jobscheduler.common.payload.HttpRequestPayload.Method;
import com.jobscheduler.common.payload.PublicAddresses;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Calls a real server on the loopback address, which only this test's handler allows. */
class HttpRequestHandlerTest {

    private static final JobContext CONTEXT =
            new JobContext(UUID.randomUUID(), UUID.randomUUID(), 1, Duration.ofSeconds(1));

    private final HttpRequestHandler handler = new HttpRequestHandler(Set.of(), address -> true);
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsTheRequestWithAStableKeyAndReturnsTheAnswer() throws Exception {
        answer(201, "caf\u00e9 \0".getBytes(StandardCharsets.UTF_8));

        HttpRequestHandler.Result result = handler.execute(
                new HttpRequestPayload(Method.POST, url(), Map.of("X-Custom", "a"), "hello"), CONTEXT);

        assertThat(result).isEqualTo(
                new HttpRequestHandler.Result(201, "text/plain", "caf\u00e9 \uFFFD", false));
        assertThat(requests).containsExactly("POST hello a " + CONTEXT.jobId());
    }

    @ParameterizedTest
    @CsvSource({"500, true", "503, true", "408, true", "429, true", "400, false", "404, false", "302, false"})
    void otherAnswersAreFailures(int status, boolean retryable) {
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Location", "/elsewhere");
            // Before the answer, because the client may check as soon as it arrives.
            requests.add("called");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });

        JobFailedException e = failure(handler);

        assertThat(e).hasMessage("The server answered with status " + status);
        assertThat(e.isRetryable()).isEqualTo(retryable);
        assertThat(requests).as("redirects are not followed").hasSize(1);
    }

    @Test
    void endlessAnswerIsCutOff() throws Exception {
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[8192];
            Arrays.fill(chunk, (byte) 'x');
            try (OutputStream body = exchange.getResponseBody()) {
                while (true) {
                    body.write(chunk);
                }
            }
        });

        HttpRequestHandler.Result result = handler.execute(get(), CONTEXT);

        assertThat(result.truncated()).isTrue();
        assertThat(result.body()).hasSize(HttpRequestHandler.MAX_BODY_BYTES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptEndsACallThatIsStillWaiting(boolean headersArrive) {
        server.createContext("/", exchange -> {
            if (headersArrive) {
                exchange.sendResponseHeaders(200, 10);
                exchange.getResponseBody().write('x');
                exchange.getResponseBody().flush();
            }
            sleep(5000);
        });
        long start = System.nanoTime();
        Thread caller = Thread.currentThread();
        Thread.ofPlatform().daemon().start(() -> {
            sleep(1000);
            caller.interrupt();
        });

        assertThat(catchThrowableOfType(InterruptedException.class, () -> handler.execute(get(), CONTEXT)))
                .isNotNull();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void internalAddressesAndOtherHostsAreRefusedWithoutACall() {
        answer(200, new byte[0]);

        JobFailedException internal = failure(new HttpRequestHandler(Set.of(), PublicAddresses::isPublic));
        JobFailedException notAllowed = failure(new HttpRequestHandler(Set.of("example.com"), address -> true));

        assertThat(internal).hasMessage("The host does not have a public address");
        assertThat(notAllowed).hasMessage("Calls to this host are not allowed");
        assertThat(List.of(internal, notAllowed)).noneMatch(JobFailedException::isRetryable);
        assertThat(requests).isEmpty();
    }

    @Test
    void unreachableServerIsRetried() {
        server.stop(0);

        assertThat(failure(handler).isRetryable()).isTrue();
    }

    @Test
    void unknownHostIsRetried() {
        JobFailedException e = catchThrowableOfType(JobFailedException.class, () -> handler.execute(
                new HttpRequestPayload(Method.GET, "http://does-not-exist.invalid/", null, null), CONTEXT));

        assertThat(e).hasMessage("The host name could not be resolved");
        assertThat(e.isRetryable()).isTrue();
    }

    private void answer(int status, byte[] body) {
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) + " "
                    + exchange.getRequestHeaders().getFirst("X-Custom") + " "
                    + exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    private JobFailedException failure(HttpRequestHandler handler) {
        return catchThrowableOfType(JobFailedException.class, () -> handler.execute(get(), CONTEXT));
    }

    private HttpRequestPayload get() {
        return new HttpRequestPayload(Method.GET, url(), null, null);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static void sleep(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
