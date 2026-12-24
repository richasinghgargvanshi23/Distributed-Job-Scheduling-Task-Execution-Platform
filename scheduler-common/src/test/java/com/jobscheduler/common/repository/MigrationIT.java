package com.jobscheduler.common.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

class MigrationIT extends RepositoryTest {

    @Autowired
    private PostgreSQLContainer postgres;

    @Test
    void controlPlanesStartingTogetherMigrateOnce() throws Exception {
        jdbc.sql("DROP DATABASE IF EXISTS migration_test").update();
        jdbc.sql("CREATE DATABASE migration_test").update();
        String url = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getFirstMappedPort()
                + "/migration_test";

        List<Integer> executed = concurrently(4, () -> flyway(url).migrate().migrationsExecuted);

        assertThat(executed.stream().mapToInt(Integer::intValue).sum()).isEqualTo(8);
        assertThat(flyway(url).info().pending()).isEmpty();
        assertThat(flyway(url).validateWithResult().validationSuccessful).isTrue();
    }

    @Test
    void runsOnTheSupportedPostgresVersion() {
        assertThat(jdbc.sql("SHOW server_version").query(String.class).single()).startsWith("18.");
    }

    private Flyway flyway(String url) {
        return Flyway.configure().dataSource(url, postgres.getUsername(), postgres.getPassword()).load();
    }
}
