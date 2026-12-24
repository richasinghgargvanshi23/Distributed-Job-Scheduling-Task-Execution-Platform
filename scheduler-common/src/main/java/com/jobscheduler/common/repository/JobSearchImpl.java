package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.Job;
import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

class JobSearchImpl implements JobSearch {

    private final EntityManager entityManager;

    JobSearchImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public Page<JobSummary> search(JobFilter filter, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page, size);
        CriteriaBuilder builder = entityManager.getCriteriaBuilder();

        CriteriaQuery<JobSummary> query = builder.createQuery(JobSummary.class);
        Root<Job> job = query.from(Job.class);
        query.select(builder.construct(JobSummary.class, job.get("id"), job.get("ownerId"), job.get("scheduleId"),
                        job.get("name"), job.get("type"), job.get("priority"), job.get("status"), job.get("attempt"),
                        job.get("nextRunAt"), job.get("createdAt"), job.get("finishedAt"), job.get("version"),
                        job.get("deletedAt"), job.get("deletedBy")))
                .where(conditions(filter, builder, job))
                // The ID breaks ties, so that no job is repeated or skipped between pages.
                .orderBy(builder.desc(job.get("createdAt")), builder.desc(job.get("id")));
        List<JobSummary> items = entityManager.createQuery(query)
                .setFirstResult(Math.toIntExact(pageRequest.getOffset()))
                .setMaxResults(size)
                .getResultList();

        CriteriaQuery<Long> count = builder.createQuery(Long.class);
        Root<Job> counted = count.from(Job.class);
        count.select(builder.count(counted)).where(conditions(filter, builder, counted));
        return new PageImpl<>(items, pageRequest, entityManager.createQuery(count).getSingleResult());
    }

    private static Predicate[] conditions(JobFilter filter, CriteriaBuilder builder, Root<Job> job) {
        List<Predicate> conditions = new ArrayList<>();
        if (filter.ownerId() != null) {
            conditions.add(builder.equal(job.get("ownerId"), filter.ownerId()));
        }
        if (filter.status() != null) {
            conditions.add(builder.equal(job.get("status"), filter.status()));
        }
        if (filter.type() != null) {
            conditions.add(builder.equal(job.get("type"), filter.type()));
        }
        if (filter.scheduleId() != null) {
            conditions.add(builder.equal(job.get("scheduleId"), filter.scheduleId()));
        }
        if (!filter.includeDeleted()) {
            conditions.add(builder.isNull(job.get("deletedAt")));
        }
        return conditions.toArray(Predicate[]::new);
    }
}
