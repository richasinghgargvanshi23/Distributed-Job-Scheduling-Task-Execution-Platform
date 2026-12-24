package com.jobscheduler.common.payload;

import java.util.List;

/** The typed form of a job's JSON payload. */
public sealed interface JobPayload
        permits HttpRequestPayload, ReportGenerationPayload, DataProcessingPayload, SimulatedPayload {

    /** Rules that involve more than a single annotated field. */
    default List<PayloadProblem> furtherProblems() {
        return List.of();
    }
}
