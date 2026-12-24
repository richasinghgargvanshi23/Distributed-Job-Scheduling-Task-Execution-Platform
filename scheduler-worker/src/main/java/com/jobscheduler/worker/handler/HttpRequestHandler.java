package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.HttpRequestPayload;
import com.jobscheduler.common.payload.PublicAddresses;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Predicate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Calls a public HTTP address. Redirects are not followed, because they could lead to an internal one. */
@Component
class HttpRequestHandler implements JobHandler<HttpRequestPayload> {

    /** Longer responses are cut off. */
    static final int MAX_BODY_BYTES = 32 * 1024;

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    record Result(int status, String contentType, String body, boolean truncated) {
    }

    private final Set<String> allowedHosts;
    private final Predicate<InetAddress> allowedAddress;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Autowired
    HttpRequestHandler(@Value("${jobscheduler.http.allowed-hosts}") Set<String> allowedHosts) {
        this(allowedHosts, PublicAddresses::isPublic);
    }

    /** For tests, whose server has a loopback address. */
    HttpRequestHandler(Set<String> allowedHosts, Predicate<InetAddress> allowedAddress) {
        this.allowedHosts = allowedHosts;
        this.allowedAddress = allowedAddress;
    }

    @Override
    public Result execute(HttpRequestPayload payload, JobContext context) throws Exception {
        URI uri = URI.create(payload.url());
        checkHost(uri.getHost());
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .method(payload.method().name(), payload.body() == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(payload.body()))
                // The same for every attempt, so that the receiver can recognise a repeated call.
                .header("Idempotency-Key", context.jobId().toString());
        if (payload.headers() != null) {
            payload.headers().forEach(request::setHeader);
        }
        HttpResponse<LimitedBody.Content> response = send(request.build());
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            // PostgreSQL does not store null characters.
            String body = new String(response.body().bytes(), StandardCharsets.UTF_8).replace('\0', '\uFFFD');
            return new Result(status, response.headers().firstValue("Content-Type").orElse(null), body,
                    response.body().truncated());
        }
        String message = "The server answered with status " + status;
        throw status >= 500 || status == 408 || status == 429
                ? JobFailedException.retryable(message)
                : JobFailedException.permanent(message);
    }

    /** Resolves the name now, because what it points to may have changed since the job was submitted. */
    private void checkHost(String host) throws JobFailedException {
        if (!allowedHosts.isEmpty() && !allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            throw JobFailedException.permanent("Calls to this host are not allowed");
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw JobFailedException.retryable("The host name could not be resolved");
        }
        for (InetAddress address : addresses) {
            if (!allowedAddress.test(address)) {
                throw JobFailedException.permanent("The host does not have a public address");
            }
        }
    }

    /** Waits without a limit of its own. When the job's time is up, the interrupt ends the exchange. */
    private HttpResponse<LimitedBody.Content> send(HttpRequest request)
            throws JobFailedException, InterruptedException {
        CompletableFuture<HttpResponse<LimitedBody.Content>> exchange =
                client.sendAsync(request, info -> new LimitedBody(MAX_BODY_BYTES));
        try {
            return exchange.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException cause) {
                String detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                throw JobFailedException.retryable("The request failed: " + detail);
            }
            throw new IllegalStateException(e.getCause());
        } finally {
            // Closes the connection if the exchange is still in progress.
            exchange.cancel(true);
        }
    }
}
