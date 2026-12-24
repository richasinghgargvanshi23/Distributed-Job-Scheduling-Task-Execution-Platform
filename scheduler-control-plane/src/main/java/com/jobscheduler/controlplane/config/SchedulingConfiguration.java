package com.jobscheduler.controlplane.config;

import com.jobscheduler.controlplane.coordination.HousekeepingProperties;
import com.jobscheduler.controlplane.schedule.SchedulingProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({SchedulingProperties.class, HousekeepingProperties.class})
class SchedulingConfiguration {

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnBooleanProperty("jobscheduler.scheduling.enabled")
    static class BackgroundPolling {
    }
}
