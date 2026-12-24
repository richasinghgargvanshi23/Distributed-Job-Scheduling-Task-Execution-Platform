package com.jobscheduler.controlplane.config;

import com.jobscheduler.common.payload.PayloadValidator;
import com.jobscheduler.controlplane.job.JobProperties;
import jakarta.validation.Validator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JobProperties.class)
class JobConfiguration {

    @Bean
    PayloadValidator payloadValidator(Validator validator) {
        return new PayloadValidator(validator);
    }
}
