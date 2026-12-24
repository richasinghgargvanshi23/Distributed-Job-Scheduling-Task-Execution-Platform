package com.jobscheduler.worker.handler;

import com.jobscheduler.common.payload.ReportGenerationPayload;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Counts the owner's jobs by type and status. Deleted jobs are left out, as everywhere else in the owner's view. */
@Component
class ReportGenerationHandler implements JobHandler<ReportGenerationPayload> {

    private static final String QUERY = """
            SELECT type || ',' || status || ',' || count(*) || ',' || sum(attempt)
            FROM jobs
            WHERE owner_id = :ownerId
              AND deleted_at IS NULL
              AND created_at >= :from
              AND created_at < :to
            GROUP BY type, status
            ORDER BY type, status
            """;

    record Result(String format, int rows, String content) {
    }

    private final JdbcClient jdbc;

    ReportGenerationHandler(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Result execute(ReportGenerationPayload payload, JobContext context) {
        List<String> rows = jdbc.sql(QUERY)
                // A query does not react to an interrupt. It ends just after the job's timeout has been noticed.
                .withQueryTimeout((int) context.timeout().toSeconds() + 1)
                .param("ownerId", context.ownerId())
                .param("from", payload.from().atOffset(ZoneOffset.UTC))
                .param("to", payload.to().atOffset(ZoneOffset.UTC))
                .query(String.class).list();
        StringBuilder csv = new StringBuilder("type,status,jobs,attempts\n");
        // Types and statuses are fixed names, so nothing needs quoting.
        rows.forEach(row -> csv.append(row).append('\n'));
        return new Result("csv", rows.size(), csv.toString());
    }
}
