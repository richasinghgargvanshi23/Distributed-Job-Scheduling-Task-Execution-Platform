package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.DataProcessingPayload;
import com.jobscheduler.common.payload.HttpRequestPayload;
import com.jobscheduler.common.payload.JobPayload;
import com.jobscheduler.common.payload.ReportGenerationPayload;
import com.jobscheduler.common.payload.SimulatedPayload;
import org.springframework.stereotype.Component;

/** Selects the handler. The compiler reports a payload type that has none. */
@Component
public class JobHandlers {

    private final JobHandler<HttpRequestPayload> httpRequest;
    private final JobHandler<ReportGenerationPayload> reportGeneration;
    private final JobHandler<DataProcessingPayload> dataProcessing;
    private final JobHandler<SimulatedPayload> simulated;

    JobHandlers(JobHandler<HttpRequestPayload> httpRequest, JobHandler<ReportGenerationPayload> reportGeneration,
            JobHandler<DataProcessingPayload> dataProcessing, JobHandler<SimulatedPayload> simulated) {
        this.httpRequest = httpRequest;
        this.reportGeneration = reportGeneration;
        this.dataProcessing = dataProcessing;
        this.simulated = simulated;
    }

    public Object execute(JobPayload payload, JobContext context) throws Exception {
        return switch (payload) {
            case HttpRequestPayload http -> httpRequest.execute(http, context);
            case ReportGenerationPayload report -> reportGeneration.execute(report, context);
            case DataProcessingPayload data -> dataProcessing.execute(data, context);
            case SimulatedPayload simulation -> simulated.execute(simulation, context);
        };
    }
}
