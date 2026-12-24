package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.JobSchedule;
import com.jobscheduler.common.domain.MisfirePolicy;
import com.jobscheduler.common.domain.OverlapPolicy;
import com.jobscheduler.common.repository.JobRepository;
import com.jobscheduler.common.repository.JobScheduleRepository;
import com.jobscheduler.common.repository.NewJob;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Turns one due schedule into a job. Any number of control-plane instances may do this at once. */
@Service
class ScheduleFirer {

    private static final Logger log = LoggerFactory.getLogger(ScheduleFirer.class);

    private final JobScheduleRepository schedules;
    private final JobRepository jobs;
    private final JsonMapper json;
    private final SchedulingProperties properties;

    ScheduleFirer(JobScheduleRepository schedules, JobRepository jobs, JsonMapper json,
            SchedulingProperties properties) {
        this.schedules = schedules;
        this.jobs = jobs;
        this.json = json;
        this.properties = properties;
    }

    /**
     * Creates the job and stores the next firing time in one transaction: either both happen, or the schedule stays
     * due.
     *
     * @return empty if the schedule was no longer due or another instance is firing it
     */
    @Transactional
    Optional<Firing> fire(UUID id) {
        Optional<JobSchedule> due = schedules.lockDue(id);
        if (due.isEmpty()) {
            return Optional.empty();
        }
        JobSchedule schedule = due.get();
        Instant now = jobs.currentTime();
        Instant planned = schedule.getNextFireAt();
        Instant next = ScheduleTrigger.of(schedule).next(planned, now);

        Firing firing;
        if (schedule.getMisfirePolicy() == MisfirePolicy.SKIP
                && planned.plus(properties.misfireGrace()).isBefore(now)) {
            firing = Firing.MISSED;
            log.info("Schedule {} missed its firing at {}, next at {}", id, planned, next);
        } else if (schedule.getOverlapPolicy() == OverlapPolicy.SKIP && jobs.existsUnfinished(id)) {
            firing = Firing.OVERLAPPED;
            log.info("Schedule {} skipped its firing at {} because an earlier job is unfinished, next at {}",
                    id, planned, next);
        } else {
            Optional<UUID> job = jobs.insertIfAbsent(newJob(schedule, planned));
            firing = job.isPresent() ? Firing.FIRED : null;
            log.info("Schedule {} fired for {}: job {}, next at {}",
                    id, planned, job.map(UUID::toString).orElse("already exists"), next);
        }
        schedules.advance(id, next, firing == Firing.FIRED);
        return Optional.ofNullable(firing);
    }

    private NewJob newJob(JobSchedule schedule, Instant planned) {
        JobTemplate template = json.readValue(schedule.getJobTemplate(), JobTemplate.class);
        // Running at the planned time rather than now lets the longest overdue of several jobs go first.
        return new NewJob(schedule.getOwnerId(), schedule.getId(), planned,
                template.name() == null ? schedule.getName() : template.name(), template.type(),
                template.payload().toString(), template.priority(), planned, template.timeoutSeconds(),
                template.retry(), null, null, template.concurrencyKey(), UUID.randomUUID().toString());
    }
}
