package com.jobscheduler.worker.config;

import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.common.payload.PayloadValidator;
import jakarta.validation.Validator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(MessagingTopology.class)
@EnableConfigurationProperties(WorkerProperties.class)
class WorkerConfiguration {

    @Bean
    PayloadValidator payloadValidator(Validator validator) {
        return new PayloadValidator(validator);
    }
}
