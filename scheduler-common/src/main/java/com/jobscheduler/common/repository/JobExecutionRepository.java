package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.JobExecution;
import java.util.List;
import java.util.UUID;
import org.springframework.data.repository.Repository;

/** Read-only: workers and recovery write executions together with the job's state. */
public interface JobExecutionRepository extends Repository<JobExecution, UUID> {

    List<JobExecution> findByJobIdOrderByAttempt(UUID jobId);
}
