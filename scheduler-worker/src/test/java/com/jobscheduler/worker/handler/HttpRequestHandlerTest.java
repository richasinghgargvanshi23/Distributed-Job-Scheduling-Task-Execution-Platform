package com.jobscheduler.worker.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.jobscheduler.common.payload.HttpRequestPayload;
import com.jobscheduler.common.payload.HttpRequestPayload.Method;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Calls a real server on the loopback address, which only this test's handler allows. */
class HttpRequestHandlerTest {

    private static final JobContext CONTEXT =
            new JobContext(UUID.randomUUID(), UUID.randomUUID(), 1, Duration.ofSeconds(1));

    private final HttpRequestHandler handler = handler(InetAddress::getAllByName, address -> true);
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
                new HttpRequestPayload(Method.POST, url("127.0.0.1"), Map.of("X-Custom", "a"), "hello"), CONTEXT);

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

    /** Otherwise the worker would stop calling anyone once the client has no connections left. */
    @Test
    @Timeout(60)
    void connectionsOfAnswersThatWereCutOffAreGivenBack() throws Exception {
        answer(200, new byte[2 * HttpRequestHandler.MAX_BODY_BYTES]);

        for (int i = 0; i <= HttpRequestHandler.MAX_CONNECTIONS; i++) {
            assertThat(handler.execute(get(), CONTEXT).truncated()).isTrue();
        }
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

        JobFailedException internal = failure(new HttpRequestHandler(Set.of()));
        JobFailedException notAllowed = failure(
                new HttpRequestHandler(Set.of("example.com"), InetAddress::getAllByName, address -> true));

        assertThat(internal).hasMessage("The host does not have a public address");
        assertThat(notAllowed).hasMessage("Calls to this host are not allowed");
        assertThat(List.of(internal, notAllowed)).noneMatch(JobFailedException::isRetryable);
        assertThat(requests).isEmpty();
    }

    /** The DNS server of an attacker answers with an allowed address first and with an internal one from then on. */
    @Test
    void connectsToTheAddressThatWasChecked() throws Exception {
        answer(200, new byte[0]);
        InetAddress checked = InetAddress.getByName("127.0.0.1");
        InetAddress internal = InetAddress.getByName("127.0.0.2");
        AtomicInteger lookups = new AtomicInteger();
        HttpRequestHandler rebinding = handler(
                host -> new InetAddress[] {lookups.getAndIncrement() == 0 ? checked : internal}, checked::equals);

        rebinding.execute(get("rebinding.example"), CONTEXT);

        assertThat(lookups).as("one lookup serves the check and the connection").hasValue(1);
        assertThat(requests).hasSize(1);
        // Every call is checked anew, and no earlier connection is reused.
        assertThat(failure(rebinding, "rebinding.example")).hasMessage("The host does not have a public address");
        assertThat(requests).hasSize(1);
    }

    @Test
    void nameWithAnInternalAddressAmongOthersIsRefused() throws Exception {
        answer(200, new byte[0]);
        InetAddress allowed = InetAddress.getByName("127.0.0.1");
        InetAddress internal = InetAddress.getByName("10.0.0.1");

        JobFailedException e = failure(
                handler(host -> new InetAddress[] {allowed, internal}, allowed::equals), "mixed.example");

        assertThat(e).hasMessage("The host does not have a public address");
        assertThat(e.isRetryable()).isFalse();
        assertThat(requests).isEmpty();
    }

    /** Nothing but the resolver checks addresses, so it must also see those that need no lookup. */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.1", "2130706433", "0x7f.1", "[::1]", "[::ffff:127.0.0.1]", "localhost",
            "169.254.169.254", "[fd00:ec2::254]", "168.63.129.16"})
    void internalAddressIsRefusedInEveryNotation(String host) {
        answer(200, new byte[0]);

        JobFailedException e = failure(new HttpRequestHandler(Set.of()), host);

        assertThat(e).isNotNull();
        assertThat(e.getMessage()).isIn("The host does not have a public address",
                "The host name could not be resolved");
        assertThat(requests).isEmpty();
    }

    @Test
    void cookiesDoNotPassFromOneJobToAnother() throws Exception {
        server.createContext("/", exchange -> {
            requests.add(String.valueOf(exchange.getRequestHeaders().getFirst("Cookie")));
            exchange.getResponseHeaders().set("Set-Cookie", "session=secret");
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });

        handler.execute(get(), CONTEXT);
        handler.execute(get(), CONTEXT);

        assertThat(requests).containsExactly("null", "null");
    }

    @ParameterizedTest
    @EnumSource(Method.class)
    void everyMethodWorksWithoutABody(Method method) throws Exception {
        answer(200, new byte[0]);

        HttpRequestHandler.Result result =
                handler.execute(new HttpRequestPayload(method, url("127.0.0.1"), null, null), CONTEXT);

        assertThat(result.status()).isEqualTo(200);
        assertThat(requests).containsExactly(method + "  null " + CONTEXT.jobId());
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

    private static HttpRequestHandler handler(CheckedDnsResolver.Lookup lookup, Predicate<InetAddress> allowed) {
        return new HttpRequestHandler(Set.of(), lookup, allowed);
    }

    private JobFailedException failure(HttpRequestHandler handler) {
        return failure(handler, "127.0.0.1");
    }

    private JobFailedException failure(HttpRequestHandler handler, String host) {
        return catchThrowableOfType(JobFailedException.class, () -> handler.execute(get(host), CONTEXT));
    }

    private HttpRequestPayload get() {
        return get("127.0.0.1");
    }

    private HttpRequestPayload get(String host) {
        return new HttpRequestPayload(Method.GET, url(host), null, null);
    }

    private String url(String host) {
        return "http://" + host + ":" + server.getAddress().getPort() + "/";
    }

    private static void sleep(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
