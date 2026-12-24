package com.jobscheduler.controlplane.deadletter;

import com.jobscheduler.common.domain.DeadLetterReason;
import com.jobscheduler.controlplane.auth.CurrentUser;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** For administrators only, as the security configuration requires for this path. */
@RestController
@RequestMapping("/api/v1/dead-letters")
class DeadLetterController {

    private final DeadLetterService deadLetters;

    DeadLetterController(DeadLetterService deadLetters) {
        this.deadLetters = deadLetters;
    }

    @GetMapping
    DeadLetterPageResponse list(
            @RequestParam(defaultValue = "false") boolean resolved,
            @RequestParam(required = false) DeadLetterReason reason,
            @RequestParam(required = false) UUID jobId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return deadLetters.list(resolved, reason, jobId, page, size);
    }

    @GetMapping("/{id}")
    DeadLetterResponse get(@PathVariable UUID id) {
        return deadLetters.get(id);
    }

    @PostMapping("/{id}/requeue")
    @ApiResponse(responseCode = "200", description = "The resolved dead letter", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", description = "It is already resolved, or has no job that is DEAD")
    DeadLetterResponse requeue(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return deadLetters.requeue(user, id);
    }

    @PostMapping("/{id}/dismiss")
    @ApiResponse(responseCode = "200", description = "The resolved dead letter", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", description = "It is already resolved")
    DeadLetterResponse dismiss(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return deadLetters.dismiss(user, id);
    }
}
