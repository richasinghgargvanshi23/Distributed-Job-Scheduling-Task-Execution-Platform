package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.JobSchedule;
import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import com.jobscheduler.common.repository.JobRepository;
import com.jobscheduler.common.repository.JobScheduleRepository;
import com.jobscheduler.controlplane.auth.CurrentUser;
import com.jobscheduler.controlplane.error.ApiException;
import com.jobscheduler.controlplane.job.JobRules;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

    private static final int PREVIEWED_FIRINGS = 5;

    /** The ID breaks ties, so that no schedule is repeated or skipped between pages. */
    private static final Sort NEWEST_FIRST = Sort.by(Sort.Direction.DESC, "createdAt", "id");

    private final JobScheduleRepository schedules;
    private final JobRepository jobs;
    private final JobRules rules;
    private final JsonMapper json;

    ScheduleService(JobScheduleRepository schedules, JobRepository jobs, JobRules rules, JsonMapper json) {
        this.schedules = schedules;
        this.jobs = jobs;
        this.rules = rules;
        this.json = json;
    }

    @Transactional
    ScheduleResponse create(CurrentUser user, CreateScheduleRequest request) {
        Instant now = jobs.currentTime();
        ScheduleTrigger trigger = ScheduleTrigger.validated(
                request.cron(), request.intervalSeconds(), timezone(request.timezone()), now);
        String template = template(request.job());
        OverlapPolicy overlap = request.overlapPolicy() == null ? OverlapPolicy.SKIP : request.overlapPolicy();
        MisfirePolicy misfire = request.misfirePolicy() == null ? MisfirePolicy.FIRE_ONCE : request.misfirePolicy();
        Instant first = trigger.first(now);
        JobSchedule schedule = trigger.cron() == null
                ? JobSchedule.interval(user.id(), request.name(), trigger.intervalSeconds(), trigger.timezone(),
                        template, overlap, misfire, first)
                : JobSchedule.cron(user.id(), request.name(), trigger.cron(), trigger.timezone(),
                        template, overlap, misfire, first);
        ScheduleResponse response = store(schedule);
        log.info("Schedule {} created, first firing at {}", response.id(), first);
        return response;
    }

    @Transactional(readOnly = true)
    SchedulePageResponse list(CurrentUser user, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page, size, NEWEST_FIRST);
        return SchedulePageResponse.from(user.isAdmin()
                ? schedules.findAllBy(pageRequest) : schedules.findByOwnerId(user.id(), pageRequest));
    }

    @Transactional(readOnly = true)
    ScheduleResponse get(CurrentUser user, UUID id) {
        Optional<JobSchedule> schedule =
                user.isAdmin() ? schedules.findById(id) : schedules.findByIdAndOwnerId(id, user.id());
        return response(schedule.orElseThrow(ScheduleService::notFound));
    }

    @Transactional
    ScheduleResponse update(CurrentUser user, UUID id, UpdateScheduleRequest request) {
        JobSchedule schedule = changeable(user, id);
        if (schedule.getVersion() != request.version()) {
            throw new ApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT",
                    "The schedule has changed since version " + request.version() + " was read");
        }
        ScheduleTrigger current = ScheduleTrigger.of(schedule);
        boolean triggerGiven = request.cron() != null || request.intervalSeconds() != null;
        Instant now = jobs.currentTime();
        ScheduleTrigger wanted = ScheduleTrigger.validated(
                triggerGiven ? request.cron() : current.cron(),
                triggerGiven ? request.intervalSeconds() : current.intervalSeconds(),
                request.timezone() == null ? current.timezone() : request.timezone(), now);
        if (!wanted.equals(current)) {
            schedule.changeTrigger(
                    wanted.cron(), wanted.intervalSeconds(), wanted.timezone(), wanted.first(now));
        }
        schedule.edit(
                request.name() == null ? schedule.getName() : request.name(),
                request.job() == null ? schedule.getJobTemplate() : template(request.job()),
                request.overlapPolicy() == null ? schedule.getOverlapPolicy() : request.overlapPolicy(),
                request.misfirePolicy() == null ? schedule.getMisfirePolicy() : request.misfirePolicy());
        ScheduleResponse response = store(schedule);
        log.info("Schedule {} updated to version {}", id, response.version());
        return response;
    }

    @Transactional
    ScheduleResponse pause(CurrentUser user, UUID id) {
        JobSchedule schedule = changeable(user, id);
        if (schedule.isEnabled()) {
            schedule.pause();
            log.info("Schedule {} paused", id);
        }
        return store(schedule);
    }

    /** Continues from now: firings missed while paused are not made up for. */
    @Transactional
    ScheduleResponse resume(CurrentUser user, UUID id) {
        JobSchedule schedule = changeable(user, id);
        if (!schedule.isEnabled()) {
            schedule.resume(ScheduleTrigger.of(schedule).first(jobs.currentTime()));
            log.info("Schedule {} resumed, next firing at {}", id, schedule.getNextFireAt());
        }
        return store(schedule);
    }

    @Transactional
    void delete(CurrentUser user, UUID id) {
        schedules.delete(changeable(user, id));
        log.info("Schedule {} deleted", id);
    }

    @Transactional(readOnly = true)
    PreviewResponse preview(PreviewRequest request) {
        Instant now = jobs.currentTime();
        ScheduleTrigger trigger = ScheduleTrigger.validated(
                request.cron(), request.intervalSeconds(), timezone(request.timezone()), now);
        return new PreviewResponse(trigger.preview(now, PREVIEWED_FIRINGS));
    }

    /** Locks the schedule, so that firing it and changing it exclude each other. */
    private JobSchedule changeable(CurrentUser user, UUID id) {
        return schedules.findForUpdate(id, user.id()).orElseThrow(() ->
                user.isAdmin() && schedules.existsById(id)
                        ? new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED",
                                "Only its owner can change this schedule")
                        : notFound());
    }

    private ScheduleResponse store(JobSchedule schedule) {
        try {
            // Flushing assigns the version and the times that the response must contain.
            return response(schedules.saveAndFlush(schedule));
        } catch (DataIntegrityViolationException e) {
            if (e.getCause() instanceof ConstraintViolationException violation
                    && "uq_schedules_owner_name".equals(violation.getConstraintName())) {
                throw new ApiException(HttpStatus.CONFLICT, "SCHEDULE_EXISTS",
                        "You already have a schedule with this name");
            }
            throw e;
        }
    }

    private String template(JobTemplateRequest request) {
        rules.validateNew(request.type(), request.payload(), "job.");
        return json.writeValueAsString(request.toTemplate());
    }

    private ScheduleResponse response(JobSchedule schedule) {
        return ScheduleResponse.from(schedule, json.readValue(schedule.getJobTemplate(), JobTemplate.class));
    }

    private static String timezone(String requested) {
        return requested == null ? CreateScheduleRequest.DEFAULT_TIMEZONE : requested;
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Schedule not found");
    }
}
