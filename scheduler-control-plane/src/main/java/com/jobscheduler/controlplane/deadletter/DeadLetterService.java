package com.jobscheduler.controlplane.deadletter;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.common.domain.DeadLetterResolution;
import com.jobscheduler.controlplane.auth.CurrentUser;
import com.jobscheduler.controlplane.error.ApiException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What administrators can do with dead letters. Executions are never changed, so the history stays complete. */
@Service
class DeadLetterService {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterService.class);

    private final DeadLetterStore store;

    DeadLetterService(DeadLetterStore store) {
        this.store = store;
    }

    @Transactional(readOnly = true)
    DeadLetterPageResponse list(boolean resolved, DeadLetterReason reason, UUID jobId, int page, int size) {
        return store.list(resolved, reason, jobId, page, size);
    }

    @Transactional(readOnly = true)
    DeadLetterResponse get(UUID id) {
        return store.find(id).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Dead letter not found"));
    }

    /** Gives the job as many new attempts as its retry policy allows. */
    @Transactional
    DeadLetterResponse requeue(CurrentUser user, UUID id) {
        DeadLetterResponse letter = get(id);
        if (letter.job() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_JOB",
                    "A malformed message belongs to no job, so there is nothing to requeue");
        }
        UUID jobId = letter.job().id();
        store.lockJob(jobId);
        resolve(user, id, DeadLetterResolution.REQUEUED);
        if (!store.requeueJob(jobId)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_JOB_STATE", "The job is no longer DEAD");
        }
        log.info("Dead letter {} resolved, job {} requeued by {}", id, jobId, user.id());
        return get(id);
    }

    /** Closes the dead letter without doing anything else. Its job stays DEAD. */
    @Transactional
    DeadLetterResponse dismiss(CurrentUser user, UUID id) {
        DeadLetterResponse letter = get(id);
        if (letter.job() != null) {
            store.lockJob(letter.job().id());
        }
        resolve(user, id, DeadLetterResolution.DISMISSED);
        log.info("Dead letter {} dismissed by {}", id, user.id());
        return get(id);
    }

    private void resolve(CurrentUser user, UUID id, DeadLetterResolution resolution) {
        if (!store.resolve(id, user.id(), resolution)) {
            throw new ApiException(HttpStatus.CONFLICT, "ALREADY_RESOLVED", "The dead letter is already resolved");
        }
    }
}
