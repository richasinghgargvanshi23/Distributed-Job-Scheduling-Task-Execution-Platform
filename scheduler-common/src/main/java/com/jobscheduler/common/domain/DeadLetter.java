package com.jobscheduler.common.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** A job, or a malformed message, that will not be processed without intervention. */
@Entity
@Table(name = "dead_letters")
public class DeadLetter {

    @Id
    private UUID id;

    private UUID jobId;

    private UUID dispatchId;

    private Integer attempt;

    @Enumerated(EnumType.STRING)
    private DeadLetterReason reason;

    private String detail;

    private String rawMessage;

    private Instant createdAt;

    private Instant resolvedAt;

    private UUID resolvedBy;

    @Enumerated(EnumType.STRING)
    private DeadLetterResolution resolution;

    protected DeadLetter() {
    }

    public UUID getId() {
        return id;
    }

    public UUID getJobId() {
        return jobId;
    }

    public UUID getDispatchId() {
        return dispatchId;
    }

    public Integer getAttempt() {
        return attempt;
    }

    public DeadLetterReason getReason() {
        return reason;
    }

    public String getDetail() {
        return detail;
    }

    public String getRawMessage() {
        return rawMessage;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public UUID getResolvedBy() {
        return resolvedBy;
    }

    public DeadLetterResolution getResolution() {
        return resolution;
    }
}
