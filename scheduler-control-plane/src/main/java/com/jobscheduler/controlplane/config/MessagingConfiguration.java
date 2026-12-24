package com.jobscheduler.controlplane.config;

import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.controlplane.dispatch.DispatchProperties;
import com.jobscheduler.controlplane.recovery.RecoveryProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(MessagingTopology.class)
@EnableConfigurationProperties({DispatchProperties.class, RecoveryProperties.class})
class MessagingConfiguration {
}
