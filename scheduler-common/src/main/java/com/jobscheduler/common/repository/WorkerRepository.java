package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.Worker;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WorkerRepository extends JpaRepository<Worker, UUID> {
}
