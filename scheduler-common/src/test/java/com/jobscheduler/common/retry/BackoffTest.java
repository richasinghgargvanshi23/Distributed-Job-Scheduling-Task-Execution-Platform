package com.jobscheduler.common.retry;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.RetryPolicy;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BackoffTest {

    private static final RetryPolicy POLICY = new RetryPolicy(10, 1000, new BigDecimal("2.00"), 60_000);

    @ParameterizedTest
    @CsvSource({"1, 1000", "2, 2000", "3, 4000", "6, 32000", "7, 60000", "20, 60000"})
    void growsUpToTheMaximum(int attempt, long expectedMs) {
        assertThat(Backoff.afterAttempt(attempt, POLICY, 0)).isEqualTo(Duration.ofMillis(expectedMs));
    }

    @ParameterizedTest
    @CsvSource({"-1, 800", "0.5, 1100", "1, 1200"})
    void variesByUpToAFifth(double variation, long expectedMs) {
        assertThat(Backoff.afterAttempt(1, POLICY, variation)).isEqualTo(Duration.ofMillis(expectedMs));
    }

    @RepeatedTest(20)
    void staysWithinTheRange() {
        assertThat(Backoff.afterAttempt(1, POLICY)).isBetween(Duration.ofMillis(800), Duration.ofMillis(1200));
    }
}
