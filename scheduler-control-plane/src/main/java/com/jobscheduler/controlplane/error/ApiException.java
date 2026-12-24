package com.jobscheduler.controlplane.error;

import java.time.Duration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

/** A failure whose message is safe to show to the caller. */
public class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final HttpStatus status;
    private final String code;
    private final transient HttpHeaders headers;

    public ApiException(HttpStatus status, String code, String detail) {
        this(status, code, detail, new HttpHeaders());
    }

    private ApiException(HttpStatus status, String code, String detail, HttpHeaders headers) {
        super(detail);
        this.status = status;
        this.code = code;
        this.headers = headers;
    }

    public static ApiException unauthorized(String code, String detail) {
        return new ApiException(HttpStatus.UNAUTHORIZED, code, detail);
    }

    public static ApiException tooManyRequests(Duration retryAfter) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter.plusMillis(999).toSeconds()));
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                "Too many attempts; try again later", headers);
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    HttpHeaders headers() {
        return headers;
    }
}
