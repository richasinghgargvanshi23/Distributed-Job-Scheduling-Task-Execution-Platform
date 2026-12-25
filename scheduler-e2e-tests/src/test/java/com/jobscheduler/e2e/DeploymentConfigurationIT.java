package com.jobscheduler.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;

/** Checks the deployment files without starting the deployment. */
class DeploymentConfigurationIT {

    private static final Duration LIMIT = Duration.ofMinutes(1);

    @TempDir
    private Path directory;

    static List<String> requiredSecrets() {
        return Deployment.REQUIRED_SECRETS;
    }

    @ParameterizedTest
    @MethodSource("requiredSecrets")
    void refusesToStartWithoutASecret(String secret) throws Exception {
        Map<String, String> settings = Deployment.secrets();
        settings.put(secret, "");

        Deployment.Result result = new Deployment(directory, settings).run(LIMIT, List.of(), "config", "--quiet");

        assertThat(result.exitCode()).isNotZero();
        assertThat(result.output()).contains("Set " + secret + " in .env");
    }

    @Test
    void registrationIsOpenUnlessItIsTurnedOff() throws Exception {
        Map<String, String> settings = Deployment.secrets();
        assertThat(registration(settings)).isEqualTo("true");

        settings.put("REGISTRATION_ENABLED", "false");
        assertThat(registration(settings)).isEqualTo("false");
    }

    @Test
    void eachServiceGetsOnlyTheSecretsItNeeds() throws Exception {
        Map<String, String> settings = Deployment.secrets();
        settings.put("ADMIN_PASSWORD", "admin-password-for-this-test");
        JsonNode services = services(settings, List.of());

        Map<String, Set<String>> holders = new TreeMap<>();
        settings.forEach((name, value) -> services.propertyStream()
                .filter(service -> service.getValue().toString().contains(value))
                .forEach(service -> holders.computeIfAbsent(name, key -> new HashSet<>()).add(service.getKey())));

        assertThat(holders).containsOnly(
                Map.entry("DB_PASSWORD", Set.of("postgres", "control-plane", "worker")),
                Map.entry("REDIS_PASSWORD", Set.of("redis", "control-plane")),
                Map.entry("RABBITMQ_PASSWORD", Set.of("rabbitmq", "control-plane", "worker")),
                Map.entry("JWT_SECRET", Set.of("control-plane")),
                Map.entry("ADMIN_PASSWORD", Set.of("control-plane")),
                Map.entry("GRAFANA_ADMIN_PASSWORD", Set.of("grafana")));
    }

    @Test
    void onlyTheApiAndTheMonitoringAreReachableAndOnlyFromThisMachine() throws Exception {
        assertThat(publishedPorts(List.of())).containsExactlyInAnyOrder(
                "control-plane 127.0.0.1 8080", "prometheus 127.0.0.1 9090", "grafana 127.0.0.1 3000");
        assertThat(publishedPorts(List.of("docker-compose.dev.yml"))).hasSize(7)
                .allMatch(port -> port.contains(" 127.0.0.1 "));
    }

    @Test
    void monitoringCannotReachTheDatabases() throws Exception {
        JsonNode services = services(Deployment.secrets(), List.of());
        for (String service : List.of("prometheus", "grafana")) {
            assertThat(services.path(service).path("networks").propertyNames()).containsExactly("monitoring");
        }
        for (String service : List.of("postgres", "redis")) {
            assertThat(services.path(service).path("networks").propertyNames()).containsExactly("data");
        }
    }

    @Test
    void theTunnelIsOffByDefaultAndIsolated() throws Exception {
        assertThat(services(Deployment.secrets(), List.of()).toString())
                .doesNotContain("cloudflared", "TRUSTED_PROXY");
        List<String> files = List.of("docker-compose.tunnel.yml");
        assertThat(services(Deployment.secrets(), files).propertyNames()).doesNotContain("cloudflared");

        Map<String, String> settings = Deployment.secrets();
        settings.put("COMPOSE_PROFILES", "tunnel");
        JsonNode services = services(settings, files);
        JsonNode tunnel = services.path("cloudflared");
        assertThat(tunnel.path("networks").propertyNames()).containsExactly("tunnel");
        assertThat(tunnel.has("ports")).isFalse();
        assertThat(tunnel.path("image").asString()).matches("cloudflare/cloudflared:\\d{4}\\.\\d+\\.\\d+");
        assertThat(services.path("control-plane").path("environment").path("TRUSTED_PROXY").asString())
                .isNotEmpty().isEqualTo(tunnel.path("networks").path("tunnel").path("ipv4_address").asString());
        assertThat(services.propertyStream()
                .filter(service -> service.getValue().path("networks").has("tunnel")).map(Map.Entry::getKey))
                .containsExactlyInAnyOrder("control-plane", "cloudflared");
        assertThat(publishedPorts(files)).hasSize(3).allMatch(port -> port.contains(" 127.0.0.1 "));
    }

    @Test
    void everyServiceIsCheckedRestartedAndLimited() throws Exception {
        services(Deployment.secrets(), List.of()).propertyStream().forEach(service -> {
            assertThat(service.getValue().path("healthcheck").path("test").size()).as(service.getKey()).isPositive();
            assertThat(service.getValue().path("restart").asString()).as(service.getKey()).isEqualTo("unless-stopped");
            assertThat(service.getValue().path("mem_limit").asLong()).as(service.getKey()).isPositive();
        });
    }

    @Test
    void theExampleEnvironmentNamesEveryVariableAndContainsNoSecret() throws Exception {
        Map<String, String> example = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Deployment.ROOT.resolve(".env.example"))) {
            if (!line.startsWith("#") && line.contains("=")) {
                example.put(line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
            }
        }
        for (String file : List.of("docker-compose.yml", "docker-compose.dev.yml")) {
            List<String> used = Pattern.compile("(?<!\\$)\\$\\{([A-Z_]+)")
                    .matcher(Files.readString(Deployment.ROOT.resolve(file))).results()
                    .map((MatchResult match) -> match.group(1)).toList();
            assertThat(used).isNotEmpty();
            assertThat(example.keySet()).as(file).containsAll(used);
        }
        for (String secret : Deployment.REQUIRED_SECRETS) {
            assertThat(example.get(secret)).as(secret).isEmpty();
        }
        assertThat(Files.readAllLines(Deployment.ROOT.resolve(".gitignore"))).contains(".env");
    }

    @Test
    void prometheusAcceptsItsConfiguration() {
        try (GenericContainer<?> promtool = new GenericContainer<>("prom/prometheus:v3.17.0")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(Deployment.ROOT.resolve("monitoring/prometheus/prometheus.yml")),
                        "/etc/prometheus/prometheus.yml")
                .withCreateContainerCmdModifier(command -> command.withEntrypoint("promtool"))
                .withCommand("check", "config", "/etc/prometheus/prometheus.yml")
                .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(1)))) {
            // Fails if the command does.
            promtool.start();
            assertThat(promtool.getLogs()).contains("SUCCESS");
        }
    }

    @Test
    void dashboardsAreCompleteAndUseTheProvisionedDataSource() throws Exception {
        String dataSources = Files.readString(
                Deployment.ROOT.resolve("monitoring/grafana/provisioning/datasources/prometheus.yml"));
        Set<String> ids = new HashSet<>();
        for (Path file : Deployment.dashboards()) {
            JsonNode dashboard = Deployment.json(file);
            assertThat(ids.add(dashboard.path("uid").asString())).as("unique ID in " + file).isTrue();
            assertThat(dashboard.path("panels").size()).isPositive();
            for (JsonNode panel : dashboard.path("panels")) {
                String name = file.getFileName() + ": " + panel.path("title").asString();
                assertThat(dataSources).as(name)
                        .contains("uid: " + panel.path("datasource").path("uid").asString("none") + "\n");
                assertThat(panel.path("description").asString()).as(name).isNotBlank();
                assertThat(panel.path("targets").size()).as(name).isPositive();
                for (JsonNode target : panel.path("targets")) {
                    assertThat(target.path("expr").asString()).as(name).isNotBlank();
                }
            }
        }
        assertThat(ids).containsExactlyInAnyOrder("jobs", "workers", "scheduling", "infrastructure");
    }

    private List<String> publishedPorts(List<String> files) throws Exception {
        List<String> ports = new ArrayList<>();
        services(Deployment.secrets(), files).propertyStream().forEach(service -> {
            for (JsonNode port : service.getValue().path("ports")) {
                ports.add(service.getKey() + " " + port.path("host_ip").asString("any") + " "
                        + port.path("target").asInt());
            }
        });
        return ports;
    }

    private String registration(Map<String, String> settings) throws Exception {
        return services(settings, List.of()).path("control-plane").path("environment")
                .path("REGISTRATION_ENABLED").asString();
    }

    private JsonNode services(Map<String, String> settings, List<String> files) throws Exception {
        Deployment.Result result =
                new Deployment(directory, settings).run(LIMIT, files, "config", "--format", "json");
        assertThat(result.exitCode()).as(result.output()).isZero();
        return Deployment.json(result.output()).path("services");
    }
}
