package com.jobscheduler.controlplane.job;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.jobscheduler.common.domain.ExecutionStatus;
import com.jobscheduler.common.domain.JobExecution;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Every attempt, first to last. */
record ExecutionsResponse(List<Item> items) {

    record Item(
            UUID id,
            int attempt,
            UUID workerId,
            ExecutionStatus status,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            @JsonRawValue @Schema(implementation = Object.class) String result,
            String error) {

        static Item from(JobExecution execution) {
            return new Item(execution.getId(), execution.getAttempt(), execution.getWorkerId(),
                    execution.getStatus(), execution.getStartedAt(), execution.getFinishedAt(),
                    execution.getDurationMs(), execution.getResult(), execution.getError());
        }
    }

    static ExecutionsResponse from(List<JobExecution> executions) {
        return new ExecutionsResponse(executions.stream().map(Item::from).toList());
    }
}
