package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.JobStatus;
import com.jobscheduler.common.domain.JobType;
import java.util.UUID;

/**
 * @param ownerId        null to include every owner's jobs
 * @param status         null for any
 * @param type           null for any
 * @param scheduleId     null for any
 * @param includeDeleted whether soft-deleted jobs are included
 */
public record JobFilter(UUID ownerId, JobStatus status, JobType type, UUID scheduleId, boolean includeDeleted) {
}
