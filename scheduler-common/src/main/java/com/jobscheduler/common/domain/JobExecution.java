package com.jobscheduler.common.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** One attempt at running a job. */
@Entity
@Table(name = "job_executions")
public class JobExecution {

    @Id
    private UUID id;

    private UUID jobId;

    private int attempt;

    private UUID workerId;

    @Enumerated(EnumType.STRING)
    private ExecutionStatus status;

    private Instant startedAt;

    private Instant finishedAt;

    private Long durationMs;

    @JdbcTypeCode(SqlTypes.JSON)
    private String result;

    private String error;

    protected JobExecution() {
    }

    public UUID getId() {
        return id;
    }

    public UUID getJobId() {
        return jobId;
    }

    public int getAttempt() {
        return attempt;
    }

    public UUID getWorkerId() {
        return workerId;
    }

    public ExecutionStatus getStatus() {
        return status;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public Long getDurationMs() {
        return durationMs;
    }

    public String getResult() {
        return result;
    }

    public String getError() {
        return error;
    }
}
