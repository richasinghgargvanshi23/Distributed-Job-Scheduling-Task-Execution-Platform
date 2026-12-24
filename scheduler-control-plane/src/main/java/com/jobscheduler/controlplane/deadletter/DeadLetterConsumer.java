package com.jobscheduler.controlplane.deadletter;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.JobMessageConverter;
import com.jobscheduler.common.messaging.MalformedMessageException;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.controlplane.monitoring.CorrelationIdFilter;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Records dead-lettered messages. A message is acknowledged only after its record is committed. */
@Component
class DeadLetterConsumer {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterConsumer.class);

    private final DeadLetterRecorder recorder;
    private final MeterRegistry metrics;
    private final Duration retryDelay;

    DeadLetterConsumer(DeadLetterRecorder recorder, MeterRegistry metrics,
            @Value("${jobscheduler.dead-letters.retry-delay}") Duration retryDelay) {
        this.recorder = recorder;
        this.metrics = metrics;
        this.retryDelay = retryDelay;
        for (DeadLetterReason reason : DeadLetterReason.values()) {
            counter(reason);
        }
    }

    @RabbitListener(queues = MessagingTopology.DEAD_LETTER_QUEUE)
    void receive(Message message, Channel channel) throws IOException, InterruptedException {
        long tag = message.getMessageProperties().getDeliveryTag();
        try {
            record(message);
        } catch (RuntimeException e) {
            log.warn("Could not record a dead letter, trying again in {}: {}", retryDelay, e.getMessage());
            // Pausing first keeps a database outage from turning into a tight loop of redeliveries.
            try {
                Thread.sleep(retryDelay);
            } finally {
                channel.basicNack(tag, false, true);
            }
            return;
        }
        channel.basicAck(tag, false);
    }

    private void record(Message message) {
        JobMessage job;
        try {
            job = JobMessageConverter.fromMessage(message);
        } catch (MalformedMessageException e) {
            if (recorder.recordMalformed(message.getBody(), e.getMessage())) {
                counter(DeadLetterReason.MALFORMED_MESSAGE).increment();
                log.warn("Recorded a malformed message: {}", e.getMessage());
            }
            return;
        }
        MDC.put(CorrelationIdFilter.MDC_KEY, job.correlationId());
        try {
            recordUnclaimed(job, "delivery_limit".equals(
                    message.getMessageProperties().getHeader("x-first-death-reason")));
        } finally {
            MDC.remove(CorrelationIdFilter.MDC_KEY);
        }
    }

    private void recordUnclaimed(JobMessage job, boolean limitReached) {
        DeadLetterReason reason =
                limitReached ? DeadLetterReason.DELIVERY_LIMIT : DeadLetterReason.NON_RETRYABLE;
        String detail = limitReached
                ? "The message was delivered too often without being processed"
                : "The message was rejected before the job was started";
        if (recorder.recordUnclaimed(job, reason, detail)) {
            counter(reason).increment();
            log.warn("Job {} is DEAD: {}", job.jobId(), detail);
        } else {
            log.info("Ignored an outdated dead letter for job {}", job.jobId());
        }
    }

    private Counter counter(DeadLetterReason reason) {
        return metrics.counter("jobscheduler.dead.letters", "reason", reason.name().toLowerCase(Locale.ROOT));
    }
}
