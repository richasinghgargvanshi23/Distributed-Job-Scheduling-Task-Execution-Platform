package com.jobscheduler.common.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.math.BigDecimal;

@Embeddable
public record RetryPolicy(
        @Column(name = "max_attempts") int maxAttempts,
        @Column(name = "backoff_initial_ms") long initialDelayMs,
        @Column(name = "backoff_multiplier", precision = 4, scale = 2) BigDecimal multiplier,
        @Column(name = "backoff_max_ms") long maxDelayMs) {
}
