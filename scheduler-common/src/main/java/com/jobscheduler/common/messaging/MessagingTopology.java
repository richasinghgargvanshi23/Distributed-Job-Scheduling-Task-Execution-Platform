package com.jobscheduler.common.messaging;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Exchanges and queues, declared by whichever application connects first and again after every reconnect. The values
 * are constants rather than settings, because the broker refuses to declare a queue again with other arguments.
 */
@Configuration(proxyBeanMethods = false)
public class MessagingTopology {

    public static final String JOBS_EXCHANGE = "jobs.exchange";
    public static final String JOBS_QUEUE = "jobs.queue";
    public static final String JOBS_ROUTING_KEY = "jobs.ready";
    public static final String DEAD_LETTER_EXCHANGE = "jobs.dlx";
    public static final String DEAD_LETTER_QUEUE = "jobs.dlq";
    public static final String DEAD_LETTER_ROUTING_KEY = "jobs.dead";

    private static final int DELIVERY_LIMIT = 20;
    private static final int UNLIMITED = -1;
    /** Well above the number of jobs that the dispatcher keeps queued. */
    private static final int MAX_LENGTH = 10_000;
    /** Must exceed the longest job timeout of 15 minutes plus the time to record the outcome. */
    private static final int CONSUMER_TIMEOUT_MS = 30 * 60 * 1000;

    @Bean
    Declarables jobTopology() {
        DirectExchange jobs = new DirectExchange(JOBS_EXCHANGE);
        DirectExchange deadLetters = new DirectExchange(DEAD_LETTER_EXCHANGE);
        Queue jobsQueue = QueueBuilder.durable(JOBS_QUEUE)
                .quorum()
                .deliveryLimit(DELIVERY_LIMIT)
                .maxLength(MAX_LENGTH)
                .overflow(QueueBuilder.Overflow.rejectPublish)
                .deadLetterExchange(DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(DEAD_LETTER_ROUTING_KEY)
                .withArgument("x-dead-letter-strategy", "at-least-once")
                .withArgument("x-consumer-timeout", CONSUMER_TIMEOUT_MS)
                .build();
        // This queue has nowhere to pass messages on to, so reaching the default limit of 20 would lose them.
        Queue deadLetterQueue = QueueBuilder.durable(DEAD_LETTER_QUEUE)
                .quorum()
                .deliveryLimit(UNLIMITED)
                .build();
        return new Declarables(jobs, deadLetters, jobsQueue, deadLetterQueue,
                BindingBuilder.bind(jobsQueue).to(jobs).with(JOBS_ROUTING_KEY),
                BindingBuilder.bind(deadLetterQueue).to(deadLetters).with(DEAD_LETTER_ROUTING_KEY));
    }
}
