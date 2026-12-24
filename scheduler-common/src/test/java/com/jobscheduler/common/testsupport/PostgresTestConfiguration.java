package com.jobscheduler.common.testsupport;

import java.util.TimeZone;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Supplies a real PostgreSQL, shared by every test context in the same JVM. */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestConfiguration {

    static {
        // The applications do this in main(), which tests do not run.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7");

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return POSTGRES;
    }
}
