package com.jobscheduler.controlplane.monitoring;

import com.jobscheduler.controlplane.monitoring.PlatformQueries.Sample;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.BooleanSupplier;
import java.util.function.ToDoubleFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The state of the whole platform as gauges. It is read at intervals rather than on each scrape, so that a slow
 * database cannot hold up the other metrics. Every instance reports the same platform, so dashboards take the maximum
 * and not the sum. While the database is unreachable the gauges have no value instead of an outdated one.
 */
@Component
class PlatformMetrics {

    private static final Logger log = LoggerFactory.getLogger(PlatformMetrics.class);

    private final PlatformQueries queries;
    private final RabbitOperations rabbit;
    private final StringRedisTemplate redis;
    private volatile Sample sample;
    private volatile double postgresUp = Double.NaN;
    private volatile double rabbitUp = Double.NaN;
    private volatile double redisUp = Double.NaN;

    PlatformMetrics(PlatformQueries queries, RabbitOperations rabbit, StringRedisTemplate redis,
            MeterRegistry metrics) {
        this.queries = queries;
        this.rabbit = rabbit;
        this.redis = redis;
        gauge(metrics, "jobscheduler.jobs", Sample::scheduledJobs, "status", "scheduled");
        gauge(metrics, "jobscheduler.jobs", Sample::retryWaitJobs, "status", "retry_wait");
        gauge(metrics, "jobscheduler.jobs", Sample::queuedJobs, "status", "queued");
        gauge(metrics, "jobscheduler.jobs", Sample::runningJobs, "status", "running");
        gauge(metrics, "jobscheduler.jobs.oldest.due.seconds", Sample::oldestDueSeconds);
        gauge(metrics, "jobscheduler.workers", Sample::activeWorkers, "status", "active");
        gauge(metrics, "jobscheduler.workers", Sample::drainingWorkers, "status", "draining");
        gauge(metrics, "jobscheduler.dead.letters.open", Sample::openDeadLetters);
        dependency(metrics, "postgresql", platform -> platform.postgresUp);
        dependency(metrics, "rabbitmq", platform -> platform.rabbitUp);
        dependency(metrics, "redis", platform -> platform.redisUp);
    }

    private void gauge(MeterRegistry metrics, String name, ToDoubleFunction<Sample> value, String... tags) {
        Gauge.builder(name, this, platform -> {
            Sample latest = platform.sample;
            return latest == null ? Double.NaN : value.applyAsDouble(latest);
        }).tags(tags).register(metrics);
    }

    private void dependency(MeterRegistry metrics, String name, ToDoubleFunction<PlatformMetrics> value) {
        Gauge.builder("jobscheduler.dependency.up", this, value).tag("dependency", name).register(metrics);
    }

    @Scheduled(fixedDelayString = "${jobscheduler.monitoring.sample-interval}")
    void sample() {
        try {
            sample = queries.sample();
            postgresUp = 1;
        } catch (RuntimeException e) {
            // The components that need the database report the outage.
            log.debug("Could not read the state of the platform", e);
            sample = null;
            postgresUp = 0;
        }
        rabbitUp = probe(() -> Boolean.TRUE.equals(rabbit.execute(Channel::isOpen)));
        redisUp = probe(() -> "PONG".equals(redis.execute((RedisCallback<String>) RedisConnection::ping)));
    }

    private static double probe(BooleanSupplier check) {
        try {
            return check.getAsBoolean() ? 1 : 0;
        } catch (RuntimeException e) {
            log.debug("A dependency is unavailable", e);
            return 0;
        }
    }
}
