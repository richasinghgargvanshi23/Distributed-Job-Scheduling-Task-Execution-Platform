package com.jobscheduler.common.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.SourceType;
import org.hibernate.annotations.UuidGenerator;

/** A worker process. Every start registers a new row, so a restart is never mistaken for its predecessor. */
@Entity
@Table(name = "workers")
public class Worker {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    private String hostname;

    private int capacity;

    @Enumerated(EnumType.STRING)
    private WorkerStatus status;

    @CreationTimestamp(source = SourceType.DB)
    private Instant startedAt;

    @CreationTimestamp(source = SourceType.DB)
    private Instant lastHeartbeatAt;

    private Instant stoppedAt;

    protected Worker() {
    }

    public Worker(String hostname, int capacity) {
        this.hostname = hostname;
        this.capacity = capacity;
        this.status = WorkerStatus.ACTIVE;
    }

    public UUID getId() {
        return id;
    }

    public String getHostname() {
        return hostname;
    }

    public int getCapacity() {
        return capacity;
    }

    public WorkerStatus getStatus() {
        return status;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getLastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    public Instant getStoppedAt() {
        return stoppedAt;
    }
}
