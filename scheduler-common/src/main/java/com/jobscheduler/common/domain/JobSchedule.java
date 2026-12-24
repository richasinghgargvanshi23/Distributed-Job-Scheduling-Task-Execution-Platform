package com.jobscheduler.common.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.SourceType;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.type.SqlTypes;

/** A template that creates jobs on a cron expression or a fixed interval. */
@Entity
@Table(name = "job_schedules")
public class JobSchedule {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    private UUID ownerId;

    private String name;

    private String cronExpression;

    private Integer intervalSeconds;

    private String timezone;

    @JdbcTypeCode(SqlTypes.JSON)
    private String jobTemplate;

    @Enumerated(EnumType.STRING)
    private OverlapPolicy overlapPolicy;

    @Enumerated(EnumType.STRING)
    private MisfirePolicy misfirePolicy;

    private boolean enabled;

    private Instant nextFireAt;

    private Instant lastFiredAt;

    @Version
    private long version;

    @CreationTimestamp(source = SourceType.DB)
    private Instant createdAt;

    @UpdateTimestamp(source = SourceType.DB)
    private Instant updatedAt;

    protected JobSchedule() {
    }

    private JobSchedule(UUID ownerId, String name, String timezone, String jobTemplate,
            OverlapPolicy overlapPolicy, MisfirePolicy misfirePolicy, Instant nextFireAt) {
        this.ownerId = ownerId;
        this.name = name;
        this.timezone = timezone;
        this.jobTemplate = jobTemplate;
        this.overlapPolicy = overlapPolicy;
        this.misfirePolicy = misfirePolicy;
        this.nextFireAt = nextFireAt;
        this.enabled = true;
    }

    public static JobSchedule cron(UUID ownerId, String name, String cronExpression, String timezone,
            String jobTemplate, OverlapPolicy overlapPolicy, MisfirePolicy misfirePolicy, Instant nextFireAt) {
        JobSchedule schedule = new JobSchedule(
                ownerId, name, timezone, jobTemplate, overlapPolicy, misfirePolicy, nextFireAt);
        schedule.cronExpression = cronExpression;
        return schedule;
    }

    public static JobSchedule interval(UUID ownerId, String name, int intervalSeconds, String timezone,
            String jobTemplate, OverlapPolicy overlapPolicy, MisfirePolicy misfirePolicy, Instant nextFireAt) {
        JobSchedule schedule = new JobSchedule(
                ownerId, name, timezone, jobTemplate, overlapPolicy, misfirePolicy, nextFireAt);
        schedule.intervalSeconds = intervalSeconds;
        return schedule;
    }

    public void edit(String name, String jobTemplate, OverlapPolicy overlapPolicy, MisfirePolicy misfirePolicy) {
        this.name = name;
        this.jobTemplate = jobTemplate;
        this.overlapPolicy = overlapPolicy;
        this.misfirePolicy = misfirePolicy;
    }

    /**
     * Replaces the trigger. Exactly one of the first two arguments must be given.
     *
     * @param nextFireAt ignored while the schedule is paused
     */
    public void changeTrigger(String cronExpression, Integer intervalSeconds, String timezone, Instant nextFireAt) {
        this.cronExpression = cronExpression;
        this.intervalSeconds = intervalSeconds;
        this.timezone = timezone;
        if (enabled) {
            this.nextFireAt = nextFireAt;
        }
    }

    public void pause() {
        this.enabled = false;
        this.nextFireAt = null;
    }

    public void resume(Instant nextFireAt) {
        this.nextFireAt = nextFireAt;
        this.enabled = true;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public String getName() {
        return name;
    }

    public String getCronExpression() {
        return cronExpression;
    }

    public Integer getIntervalSeconds() {
        return intervalSeconds;
    }

    public String getTimezone() {
        return timezone;
    }

    public String getJobTemplate() {
        return jobTemplate;
    }

    public OverlapPolicy getOverlapPolicy() {
        return overlapPolicy;
    }

    public MisfirePolicy getMisfirePolicy() {
        return misfirePolicy;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Instant getNextFireAt() {
        return nextFireAt;
    }

    public Instant getLastFiredAt() {
        return lastFiredAt;
    }

    public long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
