package com.jobscheduler.controlplane.dispatch;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Decides which due jobs run next. */
@Repository
class DueJobSelector {

    /**
     * SKIP LOCKED gives concurrent instances different jobs. Of the jobs with one concurrency key only the first in
     * line is selected, and only while the key is not in use, because the others could not start anyway. A job that
     * was submitted at just the wrong moment can slip through; the worker then finds the key busy. The first CTE is
     * materialized so that the limited, locking subquery is evaluated once. Its IDs are passed as an array, because
     * PostgreSQL cannot estimate the computed limit and would join them by reading the whole table when many jobs
     * wait. RETURNING has no defined order, hence the final sort.
     */
    private static final String SELECT_DUE = """
            WITH due AS MATERIALIZED (
                SELECT id
                FROM jobs j
                WHERE status IN ('SCHEDULED', 'RETRY_WAIT')
                  AND next_run_at <= now()
                  AND (concurrency_key IS NULL
                       OR NOT EXISTS (
                              SELECT 1 FROM jobs in_use
                              WHERE in_use.owner_id = j.owner_id
                                AND in_use.concurrency_key = j.concurrency_key
                                AND in_use.status IN ('QUEUED', 'RUNNING'))
                          AND NOT EXISTS (
                              SELECT 1 FROM jobs earlier
                              WHERE earlier.owner_id = j.owner_id
                                AND earlier.concurrency_key = j.concurrency_key
                                AND earlier.status IN ('SCHEDULED', 'RETRY_WAIT')
                                AND earlier.next_run_at <= now()
                                AND (-earlier.priority, earlier.next_run_at, earlier.id)
                                    < (-j.priority, j.next_run_at, j.id)))
                ORDER BY priority DESC, next_run_at, id
                LIMIT GREATEST(0, LEAST(:batchSize,
                                        :maxQueued - (SELECT count(*) FROM jobs WHERE status = 'QUEUED')))
                FOR UPDATE SKIP LOCKED
            ),
            queued AS (
                UPDATE jobs j
                SET status = 'QUEUED',
                    dispatch_id = gen_random_uuid(),
                    queued_at = now(),
                    published_at = NULL,
                    updated_at = now()
                WHERE j.id = ANY (ARRAY(SELECT id FROM due))
                RETURNING j.id, j.dispatch_id, j.priority, j.correlation_id, j.next_run_at
            )
            SELECT id, dispatch_id, priority, correlation_id
            FROM queued
            ORDER BY priority DESC, next_run_at, id
            """;

    private final JdbcClient jdbc;

    DueJobSelector(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Moves due jobs to QUEUED: highest priority first, then longest overdue, then by ID.
     *
     * @param batchSize the most jobs to select
     * @param maxQueued the most jobs that may be QUEUED in total; concurrent instances can each exceed it by one batch
     * @return the selected jobs in that order
     */
    @Transactional
    List<SelectedJob> select(int batchSize, int maxQueued) {
        return jdbc.sql(SELECT_DUE)
                .param("batchSize", batchSize)
                .param("maxQueued", maxQueued)
                .query(SelectedJob.class)
                .list();
    }
}
