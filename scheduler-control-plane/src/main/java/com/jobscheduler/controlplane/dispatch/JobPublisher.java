package com.jobscheduler.controlplane.dispatch;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.JobMessageConverter;
import com.jobscheduler.common.messaging.MessagingTopology;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.stereotype.Component;

/** Publishes persistent, mandatory messages and reports what the broker said about each. */
@Component
class JobPublisher {

    private static final Logger log = LoggerFactory.getLogger(JobPublisher.class);

    private final RabbitOperations rabbit;

    JobPublisher(RabbitOperations rabbit) {
        this.rabbit = rabbit;
    }

    /** Connects if necessary, which also declares the topology. */
    boolean isBrokerAvailable() {
        try {
            return Boolean.TRUE.equals(rabbit.execute(channel -> channel.isOpen()));
        } catch (AmqpException e) {
            log.debug("RabbitMQ is unavailable", e);
            return false;
        }
    }

    /**
     * Sends all messages in the given order before waiting for any confirm, so a batch costs one round trip.
     *
     * @param timeout for the whole batch
     */
    Map<SelectedJob, PublishOutcome> publish(List<SelectedJob> jobs, Duration timeout) {
        Map<SelectedJob, CorrelationData> sent = new LinkedHashMap<>();
        try {
            // One channel for the batch keeps the messages in order.
            rabbit.invoke(channel -> {
                for (SelectedJob job : jobs) {
                    CorrelationData correlation = new CorrelationData(job.dispatchId().toString());
                    channel.send(MessagingTopology.JOBS_EXCHANGE, MessagingTopology.JOBS_ROUTING_KEY,
                            JobMessageConverter.toMessage(
                                    new JobMessage(job.id(), job.dispatchId(), job.correlationId()), job.priority()),
                            correlation);
                    sent.put(job, correlation);
                }
                return null;
            });
        } catch (AmqpException e) {
            log.warn("Sending stopped after {} of {} messages: {}", sent.size(), jobs.size(), e.getMessage());
        }

        long deadline = System.nanoTime() + timeout.toNanos();
        Map<SelectedJob, PublishOutcome> outcomes = new LinkedHashMap<>();
        for (SelectedJob job : jobs) {
            CorrelationData correlation = sent.get(job);
            outcomes.put(job, correlation == null
                    ? PublishOutcome.NOT_SENT : await(correlation, deadline - System.nanoTime()));
        }
        return outcomes;
    }

    private static PublishOutcome await(CorrelationData correlation, long nanos) {
        try {
            CorrelationData.Confirm confirm = correlation.getFuture().get(Math.max(0, nanos), TimeUnit.NANOSECONDS);
            // The broker returns an unroutable message first and then confirms it like any other.
            if (correlation.getReturned() != null) {
                return PublishOutcome.UNROUTABLE;
            }
            return confirm.ack() ? PublishOutcome.CONFIRMED : PublishOutcome.REJECTED;
        } catch (TimeoutException e) {
            return PublishOutcome.TIMED_OUT;
        } catch (ExecutionException e) {
            return PublishOutcome.REJECTED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PublishOutcome.TIMED_OUT;
        }
    }
}
