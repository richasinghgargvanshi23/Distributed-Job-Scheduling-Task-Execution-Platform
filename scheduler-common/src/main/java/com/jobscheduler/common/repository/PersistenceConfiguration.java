package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.Job;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/** Imported by each application, because the shared packages lie outside their component scan. */
@Configuration(proxyBeanMethods = false)
@EntityScan(basePackageClasses = Job.class)
@EnableJpaRepositories(basePackageClasses = JobRepository.class)
public class PersistenceConfiguration {
}
