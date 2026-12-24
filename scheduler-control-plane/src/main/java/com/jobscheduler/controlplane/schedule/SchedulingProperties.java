package com.jobscheduler.controlplane.schedule;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param misfireGrace how late a firing may be before the misfire policy SKIP drops it
 */
@ConfigurationProperties("jobscheduler.scheduling")
public record SchedulingProperties(Duration misfireGrace) {
}
