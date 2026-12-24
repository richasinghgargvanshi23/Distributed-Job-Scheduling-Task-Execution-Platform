package com.jobscheduler.controlplane.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param loginPerAccount        consecutive failed logins for one username from one address
 * @param loginPerAddress        all login attempts from one address
 * @param registrationPerAddress all registrations from one address
 */
@Validated
@ConfigurationProperties("jobscheduler.security.rate-limit")
public record RateLimitProperties(
        @NotNull @Valid Limit loginPerAccount,
        @NotNull @Valid Limit loginPerAddress,
        @NotNull @Valid Limit registrationPerAddress) {

    public record Limit(@Positive int attempts, @NotNull Duration window) {
    }
}
