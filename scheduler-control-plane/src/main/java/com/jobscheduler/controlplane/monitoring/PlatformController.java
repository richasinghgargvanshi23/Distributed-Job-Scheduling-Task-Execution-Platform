package com.jobscheduler.controlplane.monitoring;

import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.messaging.MessagingTopology;
import com.jobscheduler.controlplane.error.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** For administrators only, as the security configuration requires for these paths. */
@RestController
@RequestMapping("/api/v1")
class PlatformController {

    /** @param oldestDueAt null if no due job is waiting */
    record Stats(Map<JobStatus, Long> jobs, Instant oldestDueAt) {
    }

    /** @param messages ready for delivery, without those that a consumer already holds */
    record Queue(String name, long messages, int consumers) {
    }

    record Queues(List<Queue> items) {
    }

    private final PlatformQueries queries;
    private final AmqpAdmin admin;

    PlatformController(PlatformQueries queries, AmqpAdmin admin) {
        this.queries = queries;
        this.admin = admin;
    }

    @GetMapping("/stats")
    Stats stats() {
        return new Stats(queries.countJobs(), queries.oldestDue());
    }

    @GetMapping("/queues")
    Queues queues() {
        try {
            return new Queues(Stream.of(MessagingTopology.JOBS_QUEUE, MessagingTopology.DEAD_LETTER_QUEUE)
                    .map(admin::getQueueInfo)
                    .filter(Objects::nonNull)
                    .map(queue -> new Queue(queue.getName(), queue.getMessageCount(), queue.getConsumerCount()))
                    .toList());
        } catch (AmqpException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
                    "The message broker is unavailable");
        }
    }
}
