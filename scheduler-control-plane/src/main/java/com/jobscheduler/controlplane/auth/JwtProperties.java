package com.jobscheduler.controlplane.auth;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("jobscheduler.security.jwt")
public record JwtProperties(String secret, String issuer, Duration accessTokenLifetime) {

    /** HS256 needs a key at least as long as its 256-bit output. */
    private static final int MINIMUM_SECRET_BYTES = 32;

    public JwtProperties {
        // Checked here rather than with bean validation, which would print the rejected secret.
        if (secret == null || secretBytes(secret).length < MINIMUM_SECRET_BYTES) {
            throw new IllegalArgumentException("JWT_SECRET must be set to at least " + MINIMUM_SECRET_BYTES + " bytes");
        }
        if (accessTokenLifetime == null || !accessTokenLifetime.isPositive()) {
            throw new IllegalArgumentException("The access token lifetime must be positive");
        }
    }

    public byte[] secretBytes() {
        return secretBytes(secret);
    }

    private static byte[] secretBytes(String secret) {
        return secret.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public String toString() {
        return "JwtProperties[secret=***, issuer=" + issuer + ", accessTokenLifetime=" + accessTokenLifetime + "]";
    }
}
