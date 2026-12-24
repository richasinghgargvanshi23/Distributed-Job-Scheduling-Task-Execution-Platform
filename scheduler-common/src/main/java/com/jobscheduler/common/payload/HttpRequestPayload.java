package com.jobscheduler.common.payload;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public record HttpRequestPayload(
        @NotNull Method method,
        @NotNull @Size(max = 2048) String url,
        @Size(max = 50) Map<String, String> headers,
        String body) implements JobPayload {

    public enum Method {
        GET, HEAD, POST, PUT, PATCH, DELETE
    }

    private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}");
    private static final Pattern HEADER_VALUE = Pattern.compile("[\\x20-\\x7E]{0,1000}");
    private static final Pattern IPV4_LIKE = Pattern.compile("[0-9.]+");

    private static final int MAX_PORT = 65_535;

    /** Set by the platform or the HTTP client. */
    private static final Set<String> RESERVED_HEADERS = Set.of("host", "content-length", "connection",
            "transfer-encoding", "upgrade", "expect", "idempotency-key");

    @Override
    public List<PayloadProblem> furtherProblems() {
        List<PayloadProblem> problems = new ArrayList<>();
        if (url != null) {
            String problem = urlProblem(url);
            if (problem != null) {
                problems.add(new PayloadProblem("url", problem));
            }
        }
        if (body != null && (method == Method.GET || method == Method.HEAD)) {
            problems.add(new PayloadProblem("body", "is not allowed with " + method));
        }
        if (headers != null) {
            headers.forEach((name, value) -> {
                if (!HEADER_NAME.matcher(name).matches()
                        || value == null || !HEADER_VALUE.matcher(value).matches()) {
                    problems.add(new PayloadProblem("headers", "contains an invalid header name or value"));
                } else if (RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    problems.add(new PayloadProblem("headers", "must not set " + name));
                }
            });
        }
        return problems;
    }

    /**
     * Catches addresses that are visibly internal. Host names are resolved only when the job runs, because what they
     * point to can change before then.
     */
    private static String urlProblem(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return "is not a valid URL";
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null) {
            return "must be an absolute http or https URL";
        }
        if (uri.getUserInfo() != null) {
            return "must not contain credentials";
        }
        if (uri.getPort() == 0 || uri.getPort() > MAX_PORT) {
            return "must have a port from 1 to 65535";
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".localhost") || isInternalLiteral(host)) {
            return "must point to a public address";
        }
        return null;
    }

    private static boolean isInternalLiteral(String host) {
        if (!host.startsWith("[") && !IPV4_LIKE.matcher(host).matches()) {
            return false;
        }
        try {
            // For a literal this parses the address and makes no DNS query.
            return !PublicAddresses.isPublic(InetAddress.getByName(host));
        } catch (UnknownHostException e) {
            return true;
        }
    }
}
