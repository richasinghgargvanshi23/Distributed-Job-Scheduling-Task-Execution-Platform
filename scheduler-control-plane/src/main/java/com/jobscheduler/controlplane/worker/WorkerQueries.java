package com.jobscheduler.controlplane.worker;

import com.jobscheduler.common.domain.WorkerStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class WorkerQueries {

    private static final String SELECT = """
            SELECT w.id, w.hostname, w.status, w.capacity, w.started_at, w.last_heartbeat_at, w.stopped_at,
                   (SELECT count(*) FROM jobs j WHERE j.status = 'RUNNING' AND j.worker_id = w.id) AS running_jobs
            FROM workers w
            """;

    private static final String HAS_STATUS = " WHERE (CAST(:status AS varchar) IS NULL OR status = :status) ";

    private final JdbcClient jdbc;

    WorkerQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @param status null for every status */
    WorkerPageResponse list(WorkerStatus status, int page, int size) {
        String name = status == null ? null : status.name();
        List<WorkerResponse> items = jdbc.sql(SELECT + HAS_STATUS
                        + "ORDER BY started_at DESC, id DESC LIMIT :size OFFSET :offset")
                .param("status", name)
                .param("size", size)
                .param("offset", (long) page * size)
                .query(WorkerQueries::map).list();
        long total = jdbc.sql("SELECT count(*) FROM workers" + HAS_STATUS)
                .param("status", name).query(Long.class).single();
        return new WorkerPageResponse(items, page, size, total);
    }

    Optional<WorkerResponse> find(UUID id) {
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id).query(WorkerQueries::map).optional();
    }

    private static WorkerResponse map(ResultSet row, int number) throws SQLException {
        return new WorkerResponse(row.getObject("id", UUID.class), row.getString("hostname"),
                WorkerStatus.valueOf(row.getString("status")), row.getInt("capacity"), row.getInt("running_jobs"),
                instant(row, "started_at"), instant(row, "last_heartbeat_at"), instant(row, "stopped_at"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
}
