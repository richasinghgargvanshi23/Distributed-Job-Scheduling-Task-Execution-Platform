package com.jobscheduler.controlplane.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.jobscheduler.controlplane.monitoring.PlatformQueries.Sample;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

class PlatformMetricsTest {

    private final PlatformQueries queries = mock();
    private final RabbitOperations rabbit = mock();
    private final StringRedisTemplate redis = mock();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final PlatformMetrics metrics = new PlatformMetrics(queries, rabbit, redis, registry);

    @BeforeEach
    void everythingWorks() {
        when(queries.sample()).thenReturn(new Sample(1, 2, 3.5, 4, 5, 6, 7, 8));
        doReturn(true).when(rabbit).execute(any());
        doReturn("PONG").when(redis).execute(any(RedisCallback.class));
    }

    @Test
    void hasNoValuesBeforeTheFirstSample() {
        assertThat(value("jobscheduler.jobs", "status", "running")).isNaN();
        assertThat(value("jobscheduler.dependency.up", "dependency", "redis")).isNaN();
    }

    @Test
    void showsNoOutdatedNumbersWhileTheDatabaseIsDown() {
        metrics.sample();
        assertThat(value("jobscheduler.jobs", "status", "running")).isEqualTo(5);
        assertThat(value("jobscheduler.dependency.up", "dependency", "postgresql")).isEqualTo(1);

        when(queries.sample()).thenThrow(new DataAccessResourceFailureException("down"));
        metrics.sample();

        assertThat(value("jobscheduler.jobs", "status", "running")).isNaN();
        assertThat(value("jobscheduler.workers", "status", "active")).isNaN();
        assertThat(value("jobscheduler.dependency.up", "dependency", "postgresql")).isZero();
        assertThat(value("jobscheduler.dependency.up", "dependency", "rabbitmq")).as("still checked").isEqualTo(1);
        assertThat(value("jobscheduler.dependency.up", "dependency", "redis")).as("still checked").isEqualTo(1);
    }

    @Test
    void reportsEachUnreachableDependency() {
        when(rabbit.execute(any())).thenThrow(new AmqpConnectException(new RuntimeException("down")));
        metrics.sample();
        assertThat(value("jobscheduler.dependency.up", "dependency", "rabbitmq")).isZero();
        assertThat(value("jobscheduler.dependency.up", "dependency", "redis")).isEqualTo(1);

        when(redis.execute(any(RedisCallback.class))).thenThrow(new RedisConnectionFailureException("down"));
        metrics.sample();
        assertThat(value("jobscheduler.dependency.up", "dependency", "redis")).isZero();
        assertThat(value("jobscheduler.jobs", "status", "queued")).as("unaffected").isEqualTo(4);
    }

    private double value(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }
}
