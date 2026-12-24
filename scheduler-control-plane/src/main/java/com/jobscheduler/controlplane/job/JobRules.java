package com.jobscheduler.controlplane.job;

import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.payload.PayloadValidator;
import com.jobscheduler.controlplane.error.ApiException;
import com.jobscheduler.controlplane.error.FieldProblem;
import com.jobscheduler.controlplane.error.InvalidRequestException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Rules and defaults that apply to every job, whether submitted directly or described by a schedule. */
@Component
public class JobRules {

    public static final int DEFAULT_PRIORITY = 5;
    public static final int DEFAULT_TIMEOUT_SECONDS = 300;
    private static final int MAX_PAYLOAD_BYTES = 64 * 1024;

    private final PayloadValidator payloadValidator;
    private final JobProperties properties;

    JobRules(PayloadValidator payloadValidator, JobProperties properties) {
        this.payloadValidator = payloadValidator;
        this.properties = properties;
    }

    /** @param prefix where the job stands in the request, for error messages: empty or ending with a dot */
    public void validateNew(JobType type, JsonNode payload, String prefix) {
        if (type == JobType.SIMULATED && !properties.simulatedEnabled()) {
            throw new InvalidRequestException(prefix + "type", "SIMULATED jobs are disabled");
        }
        validatePayload(type, payload, prefix);
    }

    void validatePayload(JobType type, JsonNode payload, String prefix) {
        if (payload.toString().getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "The payload must be at most 64 KB");
        }
        List<FieldProblem> problems = payloadValidator.validate(type, payload).stream()
                .map(problem -> new FieldProblem(
                        prefix + (problem.field().isEmpty() ? "payload" : "payload." + problem.field()),
                        problem.message()))
                .toList();
        if (!problems.isEmpty()) {
            throw new InvalidRequestException(problems);
        }
    }
}
