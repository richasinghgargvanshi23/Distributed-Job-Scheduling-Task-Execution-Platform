package com.jobscheduler.controlplane.job;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param simulatedEnabled whether SIMULATED jobs, meant for demonstrations and tests, are accepted
 */
@ConfigurationProperties("jobscheduler.jobs")
public record JobProperties(boolean simulatedEnabled) {
}
