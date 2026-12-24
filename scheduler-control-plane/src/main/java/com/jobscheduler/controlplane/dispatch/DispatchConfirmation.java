package com.jobscheduler.controlplane.dispatch;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Records which dispatches have reached the queue. */
@Repository
class DispatchConfirmation {

    /** A fast worker may already have claimed a job, or a user cancelled it. Then there is nothing to record. */
    private static final String CONFIRM = """
            UPDATE jobs
            SET published_at = now(),
                updated_at = now()
            WHERE id IN (:ids)
              AND dispatch_id IN (:dispatchIds)
              AND status = 'QUEUED'
            """;

    private final JdbcClient jdbc;

    DispatchConfirmation(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    void record(List<SelectedJob> confirmed) {
        // A dispatch ID belongs to one job only, so the two conditions together identify the pairs.
        jdbc.sql(CONFIRM)
                .param("ids", confirmed.stream().map(SelectedJob::id).toList())
                .param("dispatchIds", confirmed.stream().map(SelectedJob::dispatchId).toList())
                .update();
    }
}
