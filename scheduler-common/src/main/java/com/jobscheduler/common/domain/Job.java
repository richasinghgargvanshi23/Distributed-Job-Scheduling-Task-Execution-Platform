package com.jobscheduler.common.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.SourceType;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

/** One unit of work. Rows are created by {@code JobRepository.insertIfAbsent}, never by persisting this class. */
@Entity
@Table(name = "jobs")
public class Job {

    @Id
    private UUID id;

    private UUID ownerId;

    private UUID scheduleId;

    private Instant scheduledFor;

    private String name;

    @Enumerated(EnumType.STRING)
    private JobType type;

    @JdbcTypeCode(SqlTypes.JSON)
    private String payload;

    @JdbcTypeCode(SqlTypes.SMALLINT)
    private int priority;

    @Enumerated(EnumType.STRING)
    private JobStatus status;

    private Instant nextRunAt;

    private int timeoutSeconds;

    private int attempt;

    private int attemptLimit;

    @Embedded
    private RetryPolicy retryPolicy;

    private String idempotencyKey;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(length = 64)
    private String requestHash;

    private String concurrencyKey;

    private UUID dispatchId;

    private Instant queuedAt;

    private Instant publishedAt;

    private UUID workerId;

    private Instant leaseExpiresAt;

    private Instant deadlineAt;

    @JdbcTypeCode(SqlTypes.JSON)
    private String result;

    private String lastError;

    private String correlationId;

    private Instant startedAt;

    private Instant finishedAt;

    @CreationTimestamp(source = SourceType.DB)
    private Instant createdAt;

    @UpdateTimestamp(source = SourceType.DB)
    private Instant updatedAt;

    @Version
    private long version;

    private Instant deletedAt;

    private UUID deletedBy;

    protected Job() {
    }

    /** True while no worker or queue is involved, so that an edit cannot affect a dispatch in progress. */
    public boolean isEditable() {
        return deletedAt == null && (status == JobStatus.SCHEDULED || status == JobStatus.RETRY_WAIT);
    }

    /**
     * Applies a user's edit. The caller must hold the row lock.
     *
     * @throws IllegalStateException    if the job is not editable
     * @throws IllegalArgumentException if the new policy leaves no attempt to run
     */
    public void edit(String name, String payload, int priority, Instant nextRunAt, int timeoutSeconds,
            RetryPolicy retryPolicy) {
        if (!isEditable()) {
            throw new IllegalStateException("Job is " + status);
        }
        // Keeps the attempts granted by an earlier requeue.
        int newLimit = attemptLimit - this.retryPolicy.maxAttempts() + retryPolicy.maxAttempts();
        if (newLimit <= attempt) {
            throw new IllegalArgumentException("No attempts would be left");
        }
        this.name = name;
        this.payload = payload;
        this.priority = priority;
        this.nextRunAt = nextRunAt;
        this.timeoutSeconds = timeoutSeconds;
        this.retryPolicy = retryPolicy;
        this.attemptLimit = newLimit;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public UUID getScheduleId() {
        return scheduleId;
    }

    public Instant getScheduledFor() {
        return scheduledFor;
    }

    public String getName() {
        return name;
    }

    public JobType getType() {
        return type;
    }

    public String getPayload() {
        return payload;
    }

    public int getPriority() {
        return priority;
    }

    public JobStatus getStatus() {
        return status;
    }

    public Instant getNextRunAt() {
        return nextRunAt;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public int getAttempt() {
        return attempt;
    }

    public int getAttemptLimit() {
        return attemptLimit;
    }

    public RetryPolicy getRetryPolicy() {
        return retryPolicy;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public String getConcurrencyKey() {
        return concurrencyKey;
    }

    public UUID getDispatchId() {
        return dispatchId;
    }

    public Instant getQueuedAt() {
        return queuedAt;
    }

    public Instant getPublishedAt() {
        return publishedAt;
    }

    public UUID getWorkerId() {
        return workerId;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public Instant getDeadlineAt() {
        return deadlineAt;
    }

    public String getResult() {
        return result;
    }

    public String getLastError() {
        return lastError;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public long getVersion() {
        return version;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public UUID getDeletedBy() {
        return deletedBy;
    }
}
