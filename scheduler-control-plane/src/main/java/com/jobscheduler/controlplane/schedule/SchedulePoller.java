package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.repository.JobScheduleRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/** Looks for due schedules at short intervals. All state is in the database, so a restart needs no recovery step. */
@Component
class SchedulePoller {

    private static final Logger log = LoggerFactory.getLogger(SchedulePoller.class);

    private final JobScheduleRepository schedules;
    private final ScheduleFirer firer;
    private final MeterRegistry metrics;

    SchedulePoller(JobScheduleRepository schedules, ScheduleFirer firer, MeterRegistry metrics) {
        this.schedules = schedules;
        this.firer = firer;
        this.metrics = metrics;
        for (Firing firing : Firing.values()) {
            counter(firing);
        }
    }

    private Counter counter(Firing firing) {
        return metrics.counter("jobscheduler.schedule.firings", "result", firing.name().toLowerCase(Locale.ROOT));
    }

    @Scheduled(fixedDelayString = "${jobscheduler.scheduling.poll-interval}")
    void poll() {
        try {
            // Only IDs, so even a very large backlog fits in memory.
            for (UUID id : schedules.findDueIds()) {
                fire(id);
            }
        } catch (RuntimeException e) {
            // Everything stays due and is picked up by a later pass.
            log.warn("Could not check for due schedules: {}", e.getMessage());
        }
    }

    private void fire(UUID id) {
        try {
            firer.fire(id).ifPresent(firing -> counter(firing).increment());
        } catch (DataAccessResourceFailureException | TransactionException e) {
            // The database is unreachable, so trying the remaining schedules would only take time.
            throw e;
        } catch (RuntimeException e) {
            // One defective schedule must not hold up the others.
            log.error("Schedule {} could not be fired", id, e);
        }
    }
}
