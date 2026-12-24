package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.JobPayload;

/** The work of one job type. A handler holds no state, because several jobs run at the same time. */
interface JobHandler<P extends JobPayload> {

    /**
     * Should end soon after its thread is interrupted. It can run more than once for the same job, so effects outside
     * the platform should be made repeatable with {@link JobContext#jobId()}.
     *
     * @return the result, which is stored as JSON
     * @throws JobFailedException for a failure that the job's owner should be told about
     */
    Object execute(P payload, JobContext context) throws Exception;
}
