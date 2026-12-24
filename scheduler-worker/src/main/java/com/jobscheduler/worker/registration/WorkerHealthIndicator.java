package com.jobscheduler.worker.registration;

import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.stereotype.Component;

/** Reports whether the worker takes jobs. It does not while it shuts down or has lost its queue. */
@Component
class WorkerHealthIndicator extends AbstractHealthIndicator {

    private final WorkerLifecycle worker;

    WorkerHealthIndicator(WorkerLifecycle worker) {
        this.worker = worker;
    }

    @Override
    protected void doHealthCheck(Health.Builder builder) {
        builder.status(worker.isHealthy() ? "UP" : "DOWN");
    }
}
