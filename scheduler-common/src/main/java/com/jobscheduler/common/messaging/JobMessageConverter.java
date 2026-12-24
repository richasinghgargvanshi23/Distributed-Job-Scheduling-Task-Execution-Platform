package com.jobscheduler.common.messaging;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** The message format, shared so that both applications agree on it. */
public final class JobMessageConverter {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private JobMessageConverter() {
    }

    /** @param priority the job's priority, 0 to 9, which quorum queues apply strictly */
    public static Message toMessage(JobMessage message, int priority) {
        return MessageBuilder.withBody(MAPPER.writeValueAsBytes(message))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(message.dispatchId().toString())
                .setCorrelationId(message.correlationId())
                .setPriority(priority)
                .build();
    }

    public static JobMessage fromMessage(Message message) throws MalformedMessageException {
        JobMessage parsed;
        try {
            parsed = MAPPER.readValue(message.getBody(), JobMessage.class);
        } catch (JacksonException e) {
            throw new MalformedMessageException("The message is not a JSON job message", e);
        }
        if (parsed == null || parsed.jobId() == null || parsed.dispatchId() == null) {
            throw new MalformedMessageException("The message names no job or no dispatch", null);
        }
        return parsed;
    }
}
