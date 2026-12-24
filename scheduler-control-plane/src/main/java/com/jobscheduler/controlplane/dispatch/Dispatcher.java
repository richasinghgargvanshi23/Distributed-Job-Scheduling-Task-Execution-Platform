package com.jobscheduler.controlplane.dispatch;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Moves due jobs to the queue. The jobs table is the outbox: a job is first committed as QUEUED, then published, then
 * marked as published. A failure at any point leaves a QUEUED job without {@code published_at}, which the recovery of
 * lost dispatches returns to SCHEDULED.
 */
@Component
class Dispatcher {

    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);

    private final DueJobSelector selector;
    private final JobPublisher publisher;
    private final DispatchConfirmation confirmation;
    private final AmqpAdmin admin;
    private final DispatchProperties properties;
    private final MeterRegistry metrics;
    private volatile boolean paused;

    Dispatcher(DueJobSelector selector, JobPublisher publisher, DispatchConfirmation confirmation, AmqpAdmin admin,
            DispatchProperties properties, MeterRegistry metrics) {
        this.selector = selector;
        this.publisher = publisher;
        this.confirmation = confirmation;
        this.admin = admin;
        this.properties = properties;
        this.metrics = metrics;
        for (PublishOutcome outcome : PublishOutcome.values()) {
            messages(outcome);
        }
    }

    private Counter messages(PublishOutcome outcome) {
        return metrics.counter("jobscheduler.dispatch.messages", "outcome", outcome.name().toLowerCase(Locale.ROOT));
    }

    @Scheduled(fixedDelayString = "${jobscheduler.dispatch.poll-interval}")
    void poll() {
        try {
            // Checked first, so that jobs stay editable in the database during an outage.
            if (isBrokerAvailable()) {
                boolean more;
                do {
                    more = dispatchBatch();
                } while (more && !Thread.currentThread().isInterrupted());
            }
        } catch (RuntimeException e) {
            log.warn("Dispatching failed and will be repeated: {}", e.getMessage());
        }
    }

    /** @return whether to continue at once: the batch was full and every message arrived */
    private boolean dispatchBatch() {
        List<SelectedJob> jobs = selector.select(properties.batchSize(), properties.maxQueued());
        if (jobs.isEmpty()) {
            return false;
        }
        Map<SelectedJob, PublishOutcome> outcomes = publisher.publish(jobs, properties.confirmTimeout());
        Map<PublishOutcome, Integer> counts = new EnumMap<>(PublishOutcome.class);
        outcomes.values().forEach(outcome -> counts.merge(outcome, 1, Integer::sum));
        counts.forEach((outcome, count) -> messages(outcome).increment(count));

        List<SelectedJob> confirmed = jobs.stream()
                .filter(job -> outcomes.get(job) == PublishOutcome.CONFIRMED).toList();
        if (!confirmed.isEmpty()) {
            confirmation.record(confirmed);
        }
        if (confirmed.size() < jobs.size()) {
            log.warn("Dispatched {} of {} jobs, the others will be recovered: {}",
                    confirmed.size(), jobs.size(), counts);
            restoreTopology();
            return false;
        }
        log.info("Dispatched {} jobs", confirmed.size());
        return jobs.size() == properties.batchSize();
    }

    /** Someone may have deleted a queue or an exchange, which is otherwise only declared when a connection opens. */
    private void restoreTopology() {
        try {
            admin.initialize();
        } catch (AmqpException e) {
            log.debug("Could not declare the topology", e);
        }
    }

    private boolean isBrokerAvailable() {
        boolean available = publisher.isBrokerAvailable();
        if (available == paused) {
            paused = !available;
            if (paused) {
                log.warn("RabbitMQ is unavailable, dispatching is paused and jobs stay in the database");
            } else {
                log.info("RabbitMQ is available again, dispatching continues");
            }
        }
        return available;
    }
}
