package com.jobscheduler.controlplane.coordination;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;

/** Creates what further control-plane instances would have. */
public final class HousekeepingTestSupport {

    private HousekeepingTestSupport() {
    }

    public static Housekeeping instance(RedisConnectionFactory redis, DataSource database, Duration lockDuration) {
        return new Housekeeping(new HousekeepingLock(new StringRedisTemplate(redis)), JdbcClient.create(database),
                new JdbcTransactionManager(database), new HousekeepingProperties(lockDuration),
                new SimpleMeterRegistry());
    }

    /** Nothing listens on port 1. */
    public static LettuceConnectionFactory unreachableRedis() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", 1),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(200)).build());
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }
}
