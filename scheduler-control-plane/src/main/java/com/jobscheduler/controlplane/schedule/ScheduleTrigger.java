package com.jobscheduler.controlplane.schedule;

import com.jobscheduler.common.domain.JobSchedule;
import com.jobscheduler.controlplane.error.InvalidRequestException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.scheduling.support.CronExpression;

/**
 * When a schedule fires: on a cron expression or at a fixed interval.
 *
 * @param cron            null for an interval
 * @param intervalSeconds null for a cron expression
 */
record ScheduleTrigger(String cron, Integer intervalSeconds, String timezone) {

    static final int SHORTEST_INTERVAL_SECONDS = 10;

    /** An acceptable expression fires at most six times a minute, so this many include every second it names. */
    private static final int FIRINGS_TO_CHECK = 13;

    /** Checks a trigger that a user supplied. */
    static ScheduleTrigger validated(String cron, Integer intervalSeconds, String timezone, Instant now) {
        if (cron != null && intervalSeconds != null) {
            throw new InvalidRequestException("intervalSeconds", "must not be combined with cron");
        }
        if (cron == null && intervalSeconds == null) {
            throw new InvalidRequestException("cron", "either cron or intervalSeconds is required");
        }
        // Offsets such as +05:30 are rejected, because they would ignore daylight saving without saying so.
        if (!ZoneId.getAvailableZoneIds().contains(timezone)) {
            throw new InvalidRequestException("timezone", "must be a time zone name such as Asia/Kolkata");
        }
        ScheduleTrigger trigger = new ScheduleTrigger(cron, intervalSeconds, timezone);
        if (cron != null) {
            trigger.checkCron(now);
        }
        return trigger;
    }

    static ScheduleTrigger of(JobSchedule schedule) {
        return new ScheduleTrigger(
                schedule.getCronExpression(), schedule.getIntervalSeconds(), schedule.getTimezone());
    }

    /** Returns the first firing of a trigger that starts now. */
    Instant first(Instant now) {
        return cron == null ? now.plusSeconds(intervalSeconds) : nextCron(now);
    }

    /**
     * Returns the first firing after now. Intervals are counted from the planned time rather than from now, so that
     * late firings do not shift the ones that follow.
     */
    Instant next(Instant planned, Instant now) {
        if (cron != null) {
            return nextCron(now);
        }
        long elapsed = Math.max(0, Duration.between(planned, now).toSeconds());
        return planned.plusSeconds((elapsed / intervalSeconds + 1) * intervalSeconds);
    }

    List<Instant> preview(Instant now, int count) {
        List<Instant> firings = new ArrayList<>();
        Instant firing = first(now);
        while (firings.size() < count) {
            firings.add(firing);
            firing = next(firing, firing);
        }
        return firings;
    }

    private void checkCron(Instant now) {
        CronExpression expression;
        try {
            expression = CronExpression.parse(cron);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("cron", "is not a valid six-field cron expression");
        }
        if (expression.next(now.atZone(ZoneId.of(timezone))) == null) {
            throw new InvalidRequestException("cron", "never fires");
        }
        List<Instant> firings = preview(now, FIRINGS_TO_CHECK);
        for (int i = 1; i < firings.size(); i++) {
            if (Duration.between(firings.get(i - 1), firings.get(i)).toSeconds() < SHORTEST_INTERVAL_SECONDS) {
                throw new InvalidRequestException("cron",
                        "must not fire more often than every " + SHORTEST_INTERVAL_SECONDS + " seconds");
            }
        }
    }

    private Instant nextCron(Instant after) {
        ZonedDateTime next = CronExpression.parse(cron).next(after.atZone(ZoneId.of(timezone)));
        if (next == null) {
            throw new IllegalStateException("No further firing of cron expression " + cron);
        }
        return next.toInstant();
    }
}
