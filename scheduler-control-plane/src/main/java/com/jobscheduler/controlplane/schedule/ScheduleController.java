package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.controlplane.auth.CurrentUser;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/schedules")
class ScheduleController {

    private final ScheduleService schedules;

    ScheduleController(ScheduleService schedules) {
        this.schedules = schedules;
    }

    @PostMapping
    @ApiResponse(responseCode = "201", description = "The schedule was created", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", description = "You already have a schedule with this name")
    ResponseEntity<ScheduleResponse> create(
            @AuthenticationPrincipal CurrentUser user, @Valid @RequestBody CreateScheduleRequest request) {
        ScheduleResponse schedule = schedules.create(user, request);
        return ResponseEntity.created(URI.create("/api/v1/schedules/" + schedule.id())).body(schedule);
    }

    @GetMapping
    SchedulePageResponse list(
            @AuthenticationPrincipal CurrentUser user,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return schedules.list(user, page, size);
    }

    @GetMapping("/{id}")
    ScheduleResponse get(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return schedules.get(user, id);
    }

    @PatchMapping("/{id}")
    @ApiResponse(responseCode = "200", description = "The changed schedule", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", description = "The version is outdated, or the name is taken")
    ScheduleResponse update(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @Valid @RequestBody UpdateScheduleRequest request) {
        return schedules.update(user, id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        schedules.delete(user, id);
    }

    @PostMapping("/{id}/pause")
    ScheduleResponse pause(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return schedules.pause(user, id);
    }

    @PostMapping("/{id}/resume")
    ScheduleResponse resume(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return schedules.resume(user, id);
    }

    @PostMapping("/preview")
    PreviewResponse preview(@Valid @RequestBody PreviewRequest request) {
        return schedules.preview(request);
    }
}
