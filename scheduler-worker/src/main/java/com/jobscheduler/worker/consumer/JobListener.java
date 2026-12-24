package com.jobscheduler.worker.consumer;

import com.jobscheduler.common.messaging.JobMessage;
import com.jobscheduler.common.messaging.JobMessageConverter;
import com.jobscheduler.common.messaging.MalformedMessageException;
import com.jobscheduler.worker.execution.Handling;
import com.jobscheduler.worker.execution.JobProcessor;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;

/**
 * Processes messages on behalf of one worker, each on the thread that received it, and settles a message only when
 * its job's outcome is recorded.
 */
class JobListener implements ChannelAwareMessageListener {

    private static final Logger log = LoggerFactory.getLogger(JobListener.class);

    private final JobProcessor processor;
    private final UUID workerId;
    private final Duration databaseRetryDelay;
    private final BooleanSupplier draining;

    JobListener(JobProcessor processor, UUID workerId, Duration databaseRetryDelay, BooleanSupplier draining) {
        this.processor = processor;
        this.workerId = workerId;
        this.databaseRetryDelay = databaseRetryDelay;
        this.draining = draining;
    }

    @Override
    public void onMessage(Message message, Channel channel) throws InterruptedException {
        MDC.put("workerId", workerId.toString());
        try {
            settle(message, channel, handle(message));
        } finally {
            MDC.remove("workerId");
        }
    }

    private Handling handle(Message message) throws InterruptedException {
        if (draining.getAsBoolean()) {
            return Handling.RETURN;
        }
        JobMessage job;
        try {
            job = JobMessageConverter.fromMessage(message);
        } catch (MalformedMessageException e) {
            log.warn("Rejected a malformed message: {}", e.getMessage());
            return Handling.REJECT;
        }
        MDC.put("jobId", job.jobId().toString());
        MDC.put("correlationId", job.correlationId());
        try {
            return processor.process(job, workerId);
        } catch (RuntimeException e) {
            log.warn("Could not claim the job, returning its message in {}: {}", databaseRetryDelay, e.getMessage());
            // Pausing first keeps a database outage from turning into a tight loop of redeliveries.
            Thread.sleep(databaseRetryDelay);
            return Handling.RETURN;
        } finally {
            MDC.remove("jobId");
            MDC.remove("correlationId");
        }
    }

    private static void settle(Message message, Channel channel, Handling handling) {
        long tag = message.getMessageProperties().getDeliveryTag();
        try {
            switch (handling) {
                case ACKNOWLEDGE -> channel.basicAck(tag, false);
                case REJECT -> channel.basicReject(tag, false);
                // Unlike a rejection, this does not count toward the queue's delivery limit.
                case RETURN -> channel.basicNack(tag, false, true);
            }
        } catch (IOException | RuntimeException e) {
            // The broker delivers the message again. By then it is out of date and is dropped.
            log.warn("Could not settle a message, because the connection was lost: {}", e.getMessage());
        }
    }
}
