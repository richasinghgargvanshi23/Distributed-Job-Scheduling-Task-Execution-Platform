package com.jobscheduler.controlplane.job;

import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.JobType;
import com.jobscheduler.controlplane.auth.CurrentUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs")
class JobController {

    private final JobService jobs;
    private final MeterRegistry metrics;

    JobController(JobService jobs, MeterRegistry metrics) {
        this.jobs = jobs;
        this.metrics = metrics;
        for (JobType type : JobType.values()) {
            submitted(type);
        }
    }

    private Counter submitted(JobType type) {
        return metrics.counter("jobscheduler.jobs.submitted", "type", type.name());
    }

    /** Returns 201 for a new job and 200 when the idempotency key matches an earlier submission. */
    @PostMapping
    @ApiResponse(responseCode = "201", description = "The job was created", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "200", description = "The idempotency key matches this earlier job",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", description = "The idempotency key was used for a different request")
    ResponseEntity<JobResponse> submit(
            @AuthenticationPrincipal CurrentUser user,
            @RequestHeader(name = "Idempotency-Key", required = false)
            @Pattern(regexp = "[\\x21-\\x7E]{1,200}", message = "must be 1 to 200 visible ASCII characters")
            String idempotencyKey,
            @Valid @RequestBody SubmitJobRequest request) {
        JobService.Submission submission = jobs.submit(user, request, idempotencyKey);
        if (submission.created()) {
            submitted(submission.job().type()).increment();
        }
        return ResponseEntity.status(submission.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .location(URI.create("/api/v1/jobs/" + submission.job().id()))
                .body(submission.job());
    }

    @GetMapping
    JobPageResponse list(
            @AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) JobStatus status,
            @RequestParam(required = false) JobType type,
            @RequestParam(required = false) UUID scheduleId,
            @RequestParam(defaultValue = "false") boolean includeDeleted,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return jobs.list(user, status, type, scheduleId, includeDeleted, page, size);
    }

    @GetMapping("/{id}")
    JobResponse get(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean includeDeleted) {
        return jobs.get(user, id, includeDeleted);
    }

    @PatchMapping("/{id}")
    @ApiResponse(responseCode = "200", description = "The changed job", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", description = "The job has started or ended, or its version is outdated")
    JobResponse update(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @Valid @RequestBody UpdateJobRequest request) {
        return jobs.update(user, id, request);
    }

    @PostMapping("/{id}/cancel")
    @ApiResponse(responseCode = "200", description = "The cancelled job", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", description = "The job has started or ended")
    JobResponse cancel(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return jobs.cancel(user, id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @ApiResponse(responseCode = "204", description = "The job was deleted")
    @ApiResponse(responseCode = "409", description = "The job has not ended")
    void delete(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        jobs.delete(user, id);
    }

    @GetMapping("/{id}/executions")
    ExecutionsResponse executions(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean includeDeleted) {
        return jobs.executions(user, id, includeDeleted);
    }
}
