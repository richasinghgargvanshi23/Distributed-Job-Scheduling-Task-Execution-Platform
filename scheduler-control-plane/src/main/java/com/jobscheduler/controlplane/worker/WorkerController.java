package com.jobscheduler.controlplane.worker;

import com.jobscheduler.common.domain.WorkerStatus;
import com.jobscheduler.controlplane.error.ApiException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** For administrators only, as the security configuration requires for this path. */
@RestController
@RequestMapping("/api/v1/workers")
class WorkerController {

    private final WorkerQueries workers;

    WorkerController(WorkerQueries workers) {
        this.workers = workers;
    }

    @GetMapping
    WorkerPageResponse list(
            @RequestParam(required = false) WorkerStatus status,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return workers.list(status, page, size);
    }

    @GetMapping("/{id}")
    WorkerResponse get(@PathVariable UUID id) {
        return workers.find(id).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Worker not found"));
    }
}
