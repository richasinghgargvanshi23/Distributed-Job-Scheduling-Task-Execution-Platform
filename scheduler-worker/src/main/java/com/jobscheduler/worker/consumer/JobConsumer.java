package com.jobscheduler.worker.consumer;

import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.worker.config.WorkerProperties;
import com.jobscheduler.worker.execution.JobProcessor;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.ConsumeOkEvent;
import org.springframework.amqp.rabbit.listener.ListenerContainerConsumerFailedEvent;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.ApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.stereotype.Component;

/**
 * Receives messages with one consumer per slot. Each consumer runs its job itself and has its own prefetch limit, so
 * the broker never hands over more than the worker can hold.
 */
@Component
public class JobConsumer {

    private static final Logger log = LoggerFactory.getLogger(JobConsumer.class);

    private static final long RECOVERY_INTERVAL_MS = 5000;

    private final ConnectionFactory connections;
    private final AmqpAdmin admin;
    private final ApplicationContext context;
    private final JobProcessor processor;
    private final WorkerProperties properties;
    private final AtomicBoolean outage = new AtomicBoolean();
    private volatile SimpleMessageListenerContainer container;
    private volatile boolean draining;
    private volatile CountDownLatch finished;

    JobConsumer(ConnectionFactory connections, AmqpAdmin admin, ApplicationContext context, JobProcessor processor,
            WorkerProperties properties) {
        this.connections = connections;
        this.admin = admin;
        this.context = context;
        this.processor = processor;
        this.properties = properties;
    }

    public void start(UUID workerId) {
        draining = false;
        outage.set(false);
        finished = new CountDownLatch(1);
        SimpleMessageListenerContainer consumers = new SimpleMessageListenerContainer(connections);
        consumers.setApplicationContext(context);
        consumers.setAmqpAdmin(admin);
        consumers.setQueueNames(MessagingTopology.JOBS_QUEUE);
        consumers.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        consumers.setConcurrentConsumers(properties.capacity());
        consumers.setPrefetchCount(properties.prefetchPerSlot());
        // A missing queue is declared again by the dispatcher. Until then the consumers keep trying.
        consumers.setMissingQueuesFatal(false);
        consumers.setPossibleAuthenticationFailureFatal(false);
        // The topology is declared whenever a connection opens, so the consumers need not check it as well.
        consumers.setAutoDeclare(false);
        consumers.setApplicationEventPublisher(this::reportOutage);
        consumers.setRecoveryInterval(RECOVERY_INTERVAL_MS);
        // On shutdown, messages that wait behind a running job go back to the queue at once.
        consumers.setForceStop(true);
        consumers.setShutdownTimeout(properties.drainTimeout().plus(properties.interruptGrace()).toMillis());
        AtomicInteger number = new AtomicInteger();
        consumers.setConsumerTagStrategy(queue -> workerId + "-" + number.incrementAndGet());
        SimpleAsyncTaskExecutor threads = new SimpleAsyncTaskExecutor("job-slot-");
        // A handler that ignores its interrupt must not keep the process alive.
        threads.setDaemon(true);
        consumers.setTaskExecutor(threads);
        consumers.setMessageListener(
                new JobListener(processor, workerId, properties.databaseRetryDelay(), () -> draining));
        consumers.afterPropertiesSet();
        consumers.start();
        container = consumers;
    }

    /** The container itself would log every attempt of every consumer to reconnect. */
    private void reportOutage(Object event) {
        if (event instanceof ListenerContainerConsumerFailedEvent failure && outage.compareAndSet(false, true)) {
            log.warn("Not receiving jobs, trying to reconnect: {}",
                    NestedExceptionUtils.getMostSpecificCause(failure.getThrowable()).toString());
        } else if (event instanceof ConsumeOkEvent && outage.compareAndSet(true, false)) {
            log.info("Receiving jobs again");
        }
    }

    /** Stops receiving messages. Jobs in progress continue. */
    public void drain() {
        draining = true;
        container.stop(finished::countDown);
    }

    /** @return whether every job in progress has ended and its message is settled */
    public boolean awaitFinished(Duration timeout) throws InterruptedException {
        return finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    public boolean isConsuming() {
        SimpleMessageListenerContainer consumers = container;
        return consumers != null && !draining && consumers.isRunning()
                && consumers.getActiveConsumerCount() == properties.capacity();
    }
}
