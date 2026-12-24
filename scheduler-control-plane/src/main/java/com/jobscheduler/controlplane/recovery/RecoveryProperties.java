package com.jobscheduler.controlplane.recovery;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param unconfirmedAfter when a dispatch without a confirm counts as failed; must exceed the confirm timeout
 * @param lostAfter        when a confirmed dispatch counts as lost if the queue is empty
 * @param abandonedAfter   when a confirmed dispatch counts as lost even if the queue is not empty
 * @param workerTimeout    when a worker without a heartbeat counts as dead; must exceed several heartbeat intervals
 * @param graceAfterOutage how long nothing is taken from workers after a start or a database failure, so that they
 *                         can renew what expired meanwhile; should be at least their lease duration
 */
@ConfigurationProperties("jobscheduler.recovery")
public record RecoveryProperties(Duration unconfirmedAfter, Duration lostAfter, Duration abandonedAfter,
        Duration workerTimeout, Duration graceAfterOutage) {
}
