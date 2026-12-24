package com.jobscheduler.common.repository;

import org.springframework.data.domain.Page;

public interface JobSearch {

    /** Returns matching jobs, newest first. */
    Page<JobSummary> search(JobFilter filter, int page, int size);
}
