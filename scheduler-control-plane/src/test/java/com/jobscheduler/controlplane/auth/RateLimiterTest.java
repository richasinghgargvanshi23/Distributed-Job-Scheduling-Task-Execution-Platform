package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

class RateLimiterTest {

    @Test
    void allowsAttemptsQuicklyWhenRedisIsDown() {
        // Nothing listens on port 1.
        LettuceConnectionFactory unreachable = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", 1),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500)).build());
        unreachable.afterPropertiesSet();
        unreachable.start();
        try {
            RateLimiter limiter = new RateLimiter(new StringRedisTemplate(unreachable));
            RateLimitProperties.Limit limit = new RateLimitProperties.Limit(1, Duration.ofMinutes(1));
            limiter.check("warm-up", limit);

            long start = System.nanoTime();
            assertThatCode(() -> {
                limiter.check("key", limit);
                limiter.check("key", limit);
                limiter.reset("key");
            }).doesNotThrowAnyException();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        } finally {
            unreachable.destroy();
        }
    }
}
