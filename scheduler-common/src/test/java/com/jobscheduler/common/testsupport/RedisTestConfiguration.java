package com.jobscheduler.common.testsupport;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;

/** Supplies a real Redis, shared by every test context in the same JVM. */
@TestConfiguration(proxyBeanMethods = false)
public class RedisTestConfiguration {

    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:8.12.2-alpine").withExposedPorts(6379);

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return REDIS;
    }
}
