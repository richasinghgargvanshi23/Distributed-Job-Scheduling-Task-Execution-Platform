package com.jobscheduler.worker.execution;

import com.jobscheduler.worker.config.WorkerProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The jobs in this process, for renewing their leases and for ending them when their time is up or on shutdown. */
@Component
public class RunningJobs {

    private static final Logger log = LoggerFactory.getLogger(RunningJobs.class);

    private final Set<RunningJob> jobs = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor timer =
            new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().name("job-timeout").daemon().factory());
    private final JobStore store;
    private final Counter lostLeases;
    private final Counter uncertainLeases;
    private final Duration leaseLimit;
    private final Duration leaseCheckInterval;
    private volatile boolean interrupting;
    private volatile CountDownLatch abandoned = new CountDownLatch(1);

    RunningJobs(JobStore store, WorkerProperties properties, MeterRegistry metrics) {
        this.store = store;
        // Leaves the handler almost a heartbeat interval to stop before anybody else may start.
        this.leaseLimit = properties.leaseDuration().minus(properties.heartbeatInterval());
        this.leaseCheckInterval = properties.heartbeatInterval().dividedBy(5);
        this.lostLeases = metrics.counter("jobscheduler.worker.leases.lost");
        this.uncertainLeases = metrics.counter("jobscheduler.worker.leases.uncertain");
        metrics.gaugeCollectionSize("jobscheduler.worker.slots.busy", List.of(), jobs);
        metrics.gauge("jobscheduler.worker.slots.stuck", this, RunningJobs::stuck);
        timer.setRemoveOnCancelPolicy(true);
    }

    @PreDestroy
    void stopTimer() {
        timer.shutdownNow();
    }

    /** Called before a worker starts to consume. */
    public void reset() {
        interrupting = false;
        abandoned = new CountDownLatch(1);
    }

    /**
     * Does the work on the current thread and interrupts it when the job's time is up.
     *
     * @param claimStart {@link System#nanoTime} just before the job was claimed
     */
    <T> T track(ClaimedJob job, long claimStart, Function<RunningJob, T> work) {
        RunningJob running = new RunningJob(job, claimStart);
        jobs.add(running);
        List<Future<?>> checks = new ArrayList<>();
        checks.add(timer.schedule(() -> timeOut(running), job.timeoutSeconds(), TimeUnit.SECONDS));
        if (job.exclusive()) {
            long interval = leaseCheckInterval.toMillis();
            checks.add(timer.scheduleWithFixedDelay(() -> protectKey(running), interval, interval,
                    TimeUnit.MILLISECONDS));
        }
        // A job claimed just before the interrupts went out would otherwise be missed.
        if (interrupting) {
            running.interrupt(RunningJob.Interrupt.SHUTDOWN);
        }
        try {
            return work.apply(running);
        } finally {
            checks.forEach(check -> check.cancel(false));
            jobs.remove(running);
        }
    }

    private static void timeOut(RunningJob running) {
        if (running.interrupt(RunningJob.Interrupt.TIMEOUT)) {
            log.warn("Job {} attempt {} is interrupted, because it has run for {} seconds",
                    running.job().jobId(), running.job().attempt(), running.job().timeoutSeconds());
        }
    }

    /**
     * Once the lease runs out, another job with the same concurrency key may start elsewhere. A worker that cannot
     * renew the lease must therefore stop first. Jobs without a key go on, because their late result does no harm.
     */
    private void protectKey(RunningJob running) {
        if (running.leaseAge() > leaseLimit.toNanos() && running.interrupt(RunningJob.Interrupt.LEASE_LOST)) {
            uncertainLeases.increment();
            log.warn("Job {} attempt {} is interrupted, because its lease could not be renewed and its concurrency "
                    + "key may soon be given to another job", running.job().jobId(), running.job().attempt());
        }
    }

    /** Jobs that go on although they were interrupted because of their timeout. */
    public int stuck() {
        return (int) jobs.stream().filter(RunningJob::isStuck).count();
    }

    /** Extends the lease of every job here and interrupts those that have been taken away. */
    public void renewLeases(UUID workerId) {
        List<RunningJob> held = List.copyOf(jobs);
        if (held.isEmpty()) {
            return;
        }
        long start = System.nanoTime();
        Set<UUID> renewed = store.renew(workerId, held.stream().map(RunningJob::job).toList());
        for (RunningJob running : held) {
            // A job that has just finished is not renewed either. It is no longer interruptible, so it is not counted.
            if (renewed.contains(running.job().jobId())) {
                running.leaseRenewed(start);
            } else if (running.interrupt(RunningJob.Interrupt.LEASE_LOST)) {
                lostLeases.increment();
                log.warn("Job {} attempt {} no longer belongs to this worker and is interrupted",
                        running.job().jobId(), running.job().attempt());
            }
        }
    }

    public void interruptAll() {
        interrupting = true;
        long interrupted = jobs.stream()
                .filter(running -> running.interrupt(RunningJob.Interrupt.SHUTDOWN)).count();
        log.warn("Interrupted {} jobs that did not finish in time", interrupted);
    }

    /** Stops waiting for a database that does not return. The leases of the jobs concerned run out. */
    public void abandonAll() {
        abandoned.countDown();
    }

    /** @return false if the worker gave up in the meantime */
    boolean pause(Duration duration) throws InterruptedException {
        return !abandoned.await(duration.toMillis(), TimeUnit.MILLISECONDS);
    }
}
