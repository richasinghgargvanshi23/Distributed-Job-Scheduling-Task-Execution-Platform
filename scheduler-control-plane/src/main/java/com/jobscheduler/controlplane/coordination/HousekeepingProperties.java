package com.jobscheduler.controlplane.coordination;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param lockDuration how long a crashed instance keeps the others waiting; longer passes renew the lock */
@ConfigurationProperties("jobscheduler.housekeeping")
public record HousekeepingProperties(Duration lockDuration) {
}
