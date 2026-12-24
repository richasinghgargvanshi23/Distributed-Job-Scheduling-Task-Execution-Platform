package com.jobscheduler.worker.registration;

import com.jobscheduler.common.domain.WorkerStatus;
import com.jobscheduler.worker.config.WorkerProperties;
import com.jobscheduler.worker.consumer.JobConsumer;
import com.jobscheduler.worker.execution.RunningJobs;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Registers the worker, keeps its heartbeat and leases alive, and shuts it down in order. It has its own thread for
 * that, because Spring's schedulers stop as soon as a shutdown begins, while running jobs still need their leases.
 */
@Component
class WorkerLifecycle implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerLifecycle.class);

    private final WorkerRegistry registry;
    private final RunningJobs runningJobs;
    private final JobConsumer consumer;
    private final WorkerProperties properties;
    private volatile WorkerStatus status = WorkerStatus.STOPPED;
    private volatile UUID workerId;
    private volatile long lastHeartbeat;
    private ScheduledExecutorService heartbeats;

    WorkerLifecycle(WorkerRegistry registry, RunningJobs runningJobs, JobConsumer consumer,
            WorkerProperties properties, MeterRegistry metrics) {
        this.registry = registry;
        this.runningJobs = runningJobs;
        this.consumer = consumer;
        this.properties = properties;
        metrics.gauge("jobscheduler.worker.slots", properties, WorkerProperties::capacity);
        metrics.gauge("jobscheduler.worker.ready", this, worker -> worker.isHealthy() ? 1 : 0);
    }

    @Override
    public void start() {
        workerId = registry.register(properties.capacity());
        lastHeartbeat = System.nanoTime();
        runningJobs.reset();
        status = WorkerStatus.ACTIVE;
        heartbeats = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("heartbeat").daemon().factory());
        long interval = properties.heartbeatInterval().toMillis();
        heartbeats.scheduleWithFixedDelay(this::beat, interval, interval, TimeUnit.MILLISECONDS);
        consumer.start(workerId);
        log.info("Worker {} started with {} slots", workerId, properties.capacity());
    }

    /** Renews leases first, because they protect running jobs. */
    void beat() {
        try {
            runningJobs.renewLeases(workerId);
            registry.heartbeat(workerId, status);
            lastHeartbeat = System.nanoTime();
        } catch (RuntimeException e) {
            // Running jobs continue: if nobody can reach the database, nobody can take them away either.
            log.warn("Could not renew leases and heartbeat, trying again in {}: {}",
                    properties.heartbeatInterval(), e.getMessage());
        }
    }

    @Override
    public void stop() {
        log.info("Worker {} is shutting down and lets running jobs finish", workerId);
        status = WorkerStatus.DRAINING;
        heartbeats.execute(this::beat);
        consumer.drain();
        boolean finished = false;
        try {
            finished = consumer.awaitFinished(properties.drainTimeout());
            if (!finished) {
                runningJobs.interruptAll();
                finished = consumer.awaitFinished(properties.interruptGrace());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        runningJobs.abandonAll();
        heartbeats.shutdown();
        try {
            // A heartbeat still in progress would overwrite the final status.
            heartbeats.awaitTermination(properties.interruptGrace().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        status = WorkerStatus.STOPPED;
        try {
            registry.markStopped(workerId);
        } catch (RuntimeException e) {
            log.warn("Could not record that the worker has stopped: {}", e.getMessage());
        }
        if (finished) {
            log.info("Worker {} stopped", workerId);
        } else {
            log.error("Worker {} stopped although some of its jobs did not end. Their leases will run out", workerId);
        }
    }

    @Override
    public boolean isRunning() {
        return status != WorkerStatus.STOPPED;
    }

    @Override
    public boolean isAutoStartup() {
        return properties.autoStartup();
    }

    UUID workerId() {
        return workerId;
    }

    /** Whether the worker can take jobs, has a slot that is not stuck, and has recently been able to say so. */
    boolean isHealthy() {
        return status == WorkerStatus.ACTIVE && consumer.isConsuming()
                && runningJobs.stuck() < properties.capacity()
                && Duration.ofNanos(System.nanoTime() - lastHeartbeat).compareTo(properties.leaseDuration()) < 0;
    }
}
