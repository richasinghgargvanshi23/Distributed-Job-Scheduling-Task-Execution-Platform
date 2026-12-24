package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.SimulatedPayload;
import java.time.Duration;
import org.springframework.stereotype.Component;

/** Waits, then succeeds or fails as requested. */
@Component
class SimulatedHandler implements JobHandler<SimulatedPayload> {

    record Result(int attempt, int durationMs) {
    }

    @Override
    public Result execute(SimulatedPayload payload, JobContext context) throws Exception {
        long end = System.nanoTime() + Duration.ofMillis(payload.durationMs()).toNanos();
        for (long left = end - System.nanoTime(); left > 0; left = end - System.nanoTime()) {
            try {
                Thread.sleep(Duration.ofNanos(left));
            } catch (InterruptedException e) {
                if (!Boolean.TRUE.equals(payload.ignoreInterrupt())) {
                    throw e;
                }
            }
        }
        if (payload.failUntilAttempt() != null && context.attempt() < payload.failUntilAttempt()) {
            throw JobFailedException.retryable("Simulated failure of attempt " + context.attempt());
        }
        return new Result(context.attempt(), payload.durationMs());
    }
}
