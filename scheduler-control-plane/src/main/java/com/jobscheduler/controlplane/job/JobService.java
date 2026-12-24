package com.jobscheduler.controlplane.job;

import com.jobscheduler.common.domain.Job;
import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.common.domain.RetryPolicy;
import com.jobscheduler.common.repository.DeadLetterRepository;
import com.jobscheduler.common.repository.JobExecutionRepository;
import com.jobscheduler.common.repository.JobFilter;
import com.jobscheduler.common.repository.JobRepository;
import com.jobscheduler.common.repository.NewJob;
import com.jobscheduler.controlplane.auth.CurrentUser;
import com.jobscheduler.controlplane.error.ApiException;
import com.jobscheduler.controlplane.error.InvalidRequestException;
import com.jobscheduler.controlplane.monitoring.CorrelationIdFilter;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Job operations requested by users. Owners can do everything with their own jobs; administrators can additionally
 * read, but not change, the jobs of others.
 */
@Service
class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    private static final Duration FURTHEST_RUN_TIME = Duration.ofDays(365);
    private static final int IDEMPOTENT_INSERT_TRIES = 3;

    record Submission(JobResponse job, boolean created) {
    }

    private final JobRepository jobs;
    private final JobExecutionRepository executions;
    private final DeadLetterRepository deadLetters;
    private final JobRules rules;
    private final RequestHasher hasher;

    JobService(JobRepository jobs, JobExecutionRepository executions, DeadLetterRepository deadLetters,
            JobRules rules, RequestHasher hasher) {
        this.jobs = jobs;
        this.executions = executions;
        this.deadLetters = deadLetters;
        this.rules = rules;
        this.hasher = hasher;
    }

    @Transactional
    Submission submit(CurrentUser user, SubmitJobRequest request, String idempotencyKey) {
        rules.validateNew(request.type(), request.payload(), "");
        RetryPolicy retry = RetryRequest.apply(request.retry(), RetryRequest.DEFAULTS, "retry");
        int priority = request.priority() == null ? JobRules.DEFAULT_PRIORITY : request.priority();
        int timeoutSeconds = request.timeoutSeconds() == null
                ? JobRules.DEFAULT_TIMEOUT_SECONDS : request.timeoutSeconds();
        String hash = idempotencyKey == null ? null : hasher.hash(request, priority, timeoutSeconds, retry);
        NewJob job = new NewJob(user.id(), null, null, request.name(), request.type(),
                request.payload().toString(), priority, runTime(request.runAt(), request.delaySeconds()),
                timeoutSeconds, retry, idempotencyKey, hash, request.concurrencyKey(),
                MDC.get(CorrelationIdFilter.MDC_KEY));

        for (int i = 0; i < IDEMPOTENT_INSERT_TRIES; i++) {
            Optional<UUID> inserted = jobs.insertIfAbsent(job);
            if (inserted.isPresent()) {
                log.info("Job {} submitted", inserted.get());
                return new Submission(JobResponse.from(jobs.findById(inserted.get()).orElseThrow()), true);
            }
            Optional<Job> existing =
                    jobs.findByOwnerIdAndIdempotencyKeyAndDeletedAtIsNull(user.id(), idempotencyKey);
            if (existing.isPresent()) {
                if (!hash.equals(existing.get().getRequestHash())) {
                    throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                            "The idempotency key was already used for a different request");
                }
                return new Submission(JobResponse.from(existing.get()), false);
            }
            // The other job was deleted between the insert and the read, which released the key.
        }
        throw new ApiException(HttpStatus.CONFLICT, "CONCURRENT_CHANGE", "Please repeat the request");
    }

    @Transactional(readOnly = true)
    JobResponse get(CurrentUser user, UUID id, boolean includeDeleted) {
        return JobResponse.from(readable(user, id, includeDeleted));
    }

    @Transactional(readOnly = true)
    JobPageResponse list(CurrentUser user, JobStatus status, JobType type, UUID scheduleId, boolean includeDeleted,
            int page, int size) {
        requireAdminFor(includeDeleted, user);
        UUID owner = user.isAdmin() ? null : user.id();
        return JobPageResponse.from(
                jobs.search(new JobFilter(owner, status, type, scheduleId, includeDeleted), page, size));
    }

    @Transactional(readOnly = true)
    ExecutionsResponse executions(CurrentUser user, UUID id, boolean includeDeleted) {
        Job job = readable(user, id, includeDeleted);
        return ExecutionsResponse.from(executions.findByJobIdOrderByAttempt(job.getId()));
    }

    @Transactional
    JobResponse update(CurrentUser user, UUID id, UpdateJobRequest request) {
        Job job = jobs.findForUpdate(id, user.id()).orElseThrow(() -> notChangeable(user, id));
        if (!job.isEditable()) {
            throw invalidState(job, "changed");
        }
        if (job.getVersion() != request.version()) {
            throw new ApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT",
                    "The job has changed since version " + request.version() + " was read");
        }
        if (request.payload() != null && !request.payload().isNull()) {
            rules.validatePayload(job.getType(), request.payload(), "");
        }
        Instant runTime = runTime(request.runAt(), request.delaySeconds());
        RetryPolicy retry = RetryRequest.apply(request.retry(), job.getRetryPolicy(), "retry");
        try {
            job.edit(
                    request.name() == null ? job.getName() : request.name(),
                    request.payload() == null || request.payload().isNull()
                            ? job.getPayload() : request.payload().toString(),
                    request.priority() == null ? job.getPriority() : request.priority(),
                    runTime == null ? job.getNextRunAt() : runTime,
                    request.timeoutSeconds() == null ? job.getTimeoutSeconds() : request.timeoutSeconds(),
                    retry);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("retry.maxAttempts", "must exceed the attempts already made");
        }
        // Assigns the new version, which the response must contain.
        jobs.flush();
        log.info("Job {} updated to version {}", id, job.getVersion());
        return JobResponse.from(job);
    }

    @Transactional
    JobResponse cancel(CurrentUser user, UUID id) {
        if (jobs.cancel(id, user.id()) == 0) {
            throw changeRefused(user, id, "cancelled");
        }
        log.info("Job {} cancelled", id);
        return JobResponse.from(jobs.findById(id).orElseThrow());
    }

    @Transactional
    void delete(CurrentUser user, UUID id) {
        if (jobs.softDelete(id, user.id()) == 0) {
            throw changeRefused(user, id, "deleted");
        }
        deadLetters.resolveForDeletedJob(id, user.id());
        log.info("Job {} deleted", id);
    }

    private Job readable(CurrentUser user, UUID id, boolean includeDeleted) {
        requireAdminFor(includeDeleted, user);
        Optional<Job> job = user.isAdmin()
                ? jobs.findById(id).filter(found -> includeDeleted || found.getDeletedAt() == null)
                : jobs.findByIdAndOwnerIdAndDeletedAtIsNull(id, user.id());
        return job.orElseThrow(JobService::notFound);
    }

    private static void requireAdminFor(boolean includeDeleted, CurrentUser user) {
        if (includeDeleted && !user.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED",
                    "Only administrators can read deleted jobs");
        }
    }

    /** Explains why a conditional update matched no row. */
    private ApiException changeRefused(CurrentUser user, UUID id, String action) {
        return jobs.findByIdAndOwnerIdAndDeletedAtIsNull(id, user.id())
                .map(job -> invalidState(job, action))
                .orElseGet(() -> notChangeable(user, id));
    }

    /** An administrator can see the job, so pretending that it does not exist would only confuse. */
    private ApiException notChangeable(CurrentUser user, UUID id) {
        boolean visible = user.isAdmin() && jobs.findById(id).filter(job -> job.getDeletedAt() == null).isPresent();
        return visible
                ? new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Only its owner can change this job")
                : notFound();
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Job not found");
    }

    private static ApiException invalidState(Job job, String action) {
        return new ApiException(HttpStatus.CONFLICT, "INVALID_JOB_STATE",
                "A job that is " + job.getStatus() + " cannot be " + action);
    }

    /**
     * Returns the time to run at, or null if none was requested. A past time means as soon as possible; rejecting it
     * would break the repetition of an idempotent request.
     */
    private Instant runTime(Instant runAt, Integer delaySeconds) {
        if (runAt == null && delaySeconds == null) {
            return null;
        }
        if (runAt != null && delaySeconds != null) {
            throw new InvalidRequestException("delaySeconds", "must not be combined with runAt");
        }
        Instant now = jobs.currentTime();
        if (delaySeconds != null) {
            return now.plusSeconds(delaySeconds);
        }
        if (Duration.between(now, runAt).abs().compareTo(FURTHEST_RUN_TIME) > 0) {
            throw new InvalidRequestException("runAt", "must be within 365 days of now");
        }
        return runAt;
    }
}
