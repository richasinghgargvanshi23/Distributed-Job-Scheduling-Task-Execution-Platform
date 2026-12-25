package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.HttpRequestPayload;
import com.jobscheduler.common.payload.PublicAddresses;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Predicate;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Calls a public HTTP address. {@link CheckedDnsResolver} checks the address of every connection. Redirects are not
 * followed and proxies are not used, because both could lead around that check.
 */
@Component
class HttpRequestHandler implements JobHandler<HttpRequestPayload> {

    /** Longer responses are cut off. */
    static final int MAX_BODY_BYTES = 32 * 1024;

    private static final Timeout CONNECT_TIMEOUT = Timeout.ofSeconds(10);

    /** More than a worker can have slots, so that no job waits for another one's connection. */
    static final int MAX_CONNECTIONS = 1000;

    record Result(int status, String contentType, String body, boolean truncated) {
    }

    private record Answer(int status, String contentType, byte[] body, boolean truncated) {
    }

    private final Set<String> allowedHosts;
    private final CloseableHttpClient client;

    @Autowired
    HttpRequestHandler(@Value("${jobscheduler.http.allowed-hosts}") Set<String> allowedHosts) {
        this(allowedHosts, InetAddress::getAllByName, PublicAddresses::isPublic);
    }

    /** For tests, whose server has a loopback address. */
    HttpRequestHandler(Set<String> allowedHosts, CheckedDnsResolver.Lookup lookup,
            Predicate<InetAddress> allowedAddress) {
        this.allowedHosts = allowedHosts;
        this.client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setDnsResolver(new CheckedDnsResolver(lookup, allowedAddress))
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(CONNECT_TIMEOUT)
                                .build())
                        .setMaxConnTotal(MAX_CONNECTIONS)
                        .setMaxConnPerRoute(MAX_CONNECTIONS)
                        .build())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setProtocolUpgradeEnabled(false)
                        .build())
                // Every call has its own connection, whose address has just been checked.
                .setConnectionReuseStrategy((request, response, context) -> false)
                .disableRedirectHandling()
                // The platform decides about repeating a job.
                .disableAutomaticRetries()
                // Nothing may pass from one job to another.
                .disableCookieManagement()
                .disableAuthCaching()
                .disableContentCompression()
                .build();
    }

    @PreDestroy
    void close() throws IOException {
        client.close();
    }

    @Override
    public Result execute(HttpRequestPayload payload, JobContext context) throws Exception {
        URI uri = URI.create(payload.url());
        if (!allowedHosts.isEmpty() && !allowedHosts.contains(uri.getHost().toLowerCase(Locale.ROOT))) {
            throw JobFailedException.permanent("Calls to this host are not allowed");
        }
        HttpUriRequestBase request = new HttpUriRequestBase(payload.method().name(), uri);
        if (payload.body() != null) {
            request.setEntity(new ByteArrayEntity(payload.body().getBytes(StandardCharsets.UTF_8), null));
        }
        // The same for every attempt, so that the receiver can recognise a repeated call.
        request.setHeader("Idempotency-Key", context.jobId().toString());
        if (payload.headers() != null) {
            payload.headers().forEach(request::setHeader);
        }
        Answer answer = send(request);
        int status = answer.status();
        if (status >= 200 && status < 300) {
            // PostgreSQL does not store null characters.
            String body = new String(answer.body(), StandardCharsets.UTF_8).replace('\0', '\uFFFD');
            return new Result(status, answer.contentType(), body, answer.truncated());
        }
        String message = "The server answered with status " + status;
        throw status >= 500 || status == 408 || status == 429
                ? JobFailedException.retryable(message)
                : JobFailedException.permanent(message);
    }

    /**
     * Waits without a limit of its own. When the job's time is up, the interrupt ends the exchange. The exchange has a
     * thread of its own, because a thread that waits for the network does not react to an interrupt.
     */
    private Answer send(HttpUriRequestBase request) throws JobFailedException, InterruptedException {
        FutureTask<Answer> exchange = new FutureTask<>(() -> exchange(request));
        Thread.ofVirtual().name("http-request").start(exchange);
        try {
            return exchange.get();
        } catch (ExecutionException e) {
            throw failure(e.getCause());
        } finally {
            // Closes the connection if the exchange is still in progress.
            request.abort();
        }
    }

    private static JobFailedException failure(Throwable cause) {
        return switch (cause) {
            case CheckedDnsResolver.ForbiddenAddressException forbidden ->
                    JobFailedException.permanent("The host does not have a public address");
            case UnknownHostException unknown ->
                    JobFailedException.retryable("The host name could not be resolved");
            case IOException e -> JobFailedException.retryable("The request failed: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            default -> throw new IllegalStateException(cause);
        };
    }

    private Answer exchange(HttpUriRequestBase request) throws IOException, HttpException {
        // Not closed here: that would first read the rest of the body, however long it is. send() aborts it instead.
        ClassicHttpResponse response = client.executeOpen(null, request, null);
        Header contentType = response.getFirstHeader("Content-Type");
        byte[] body = response.getEntity() == null || response.getEntity().getContent() == null
                ? new byte[0]
                : response.getEntity().getContent().readNBytes(MAX_BODY_BYTES + 1);
        boolean truncated = body.length > MAX_BODY_BYTES;
        return new Answer(response.getCode(), contentType == null ? null : contentType.getValue(),
                truncated ? Arrays.copyOf(body, MAX_BODY_BYTES) : body, truncated);
    }
}
