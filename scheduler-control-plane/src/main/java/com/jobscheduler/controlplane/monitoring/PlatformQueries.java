package com.jobscheduler.controlplane.monitoring;

import com.jobscheduler.common.domain.JobStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Counts across all users. */
@Repository
class PlatformQueries {

    /** Reads only unfinished jobs, live workers and open dead letters, so it stays cheap as history grows. */
    private static final String SAMPLE = """
            SELECT waiting.*, queued.*, running.*, live.*, dead_letters.*
            FROM (SELECT count(*) FILTER (WHERE status = 'SCHEDULED') AS scheduled_jobs,
                         count(*) FILTER (WHERE status = 'RETRY_WAIT') AS retry_wait_jobs,
                         greatest(0, coalesce(extract(epoch FROM now() - min(next_run_at)), 0)) AS oldest_due_seconds
                  FROM jobs WHERE status IN ('SCHEDULED', 'RETRY_WAIT')) waiting,
                 (SELECT count(*) AS queued_jobs FROM jobs WHERE status = 'QUEUED') queued,
                 (SELECT count(*) AS running_jobs FROM jobs WHERE status = 'RUNNING') running,
                 (SELECT count(*) FILTER (WHERE status = 'ACTIVE') AS active_workers,
                         count(*) FILTER (WHERE status = 'DRAINING') AS draining_workers
                  FROM workers WHERE status IN ('ACTIVE', 'DRAINING')) live,
                 (SELECT count(*) AS open_dead_letters FROM dead_letters WHERE resolved_at IS NULL) dead_letters
            """;

    record Sample(long scheduledJobs, long retryWaitJobs, double oldestDueSeconds, long queuedJobs, long runningJobs,
            long activeWorkers, long drainingWorkers, long openDeadLetters) {
    }

    private final JdbcClient jdbc;

    PlatformQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Sample sample() {
        return jdbc.sql(SAMPLE).query(Sample.class).single();
    }

    /** @return a count for every status, without deleted jobs */
    Map<JobStatus, Long> countJobs() {
        Map<JobStatus, Long> counts = new EnumMap<>(JobStatus.class);
        for (JobStatus status : JobStatus.values()) {
            counts.put(status, 0L);
        }
        jdbc.sql("SELECT status, count(*) AS jobs FROM jobs WHERE deleted_at IS NULL GROUP BY status")
                .query((ResultSet row) -> {
                    counts.put(JobStatus.valueOf(row.getString("status")), row.getLong("jobs"));
                });
        return counts;
    }

    /** @return when the job that has waited longest was due, or null if none is waiting */
    Instant oldestDue() {
        return jdbc.sql("""
                SELECT min(next_run_at) AS oldest
                FROM jobs
                WHERE status IN ('SCHEDULED', 'RETRY_WAIT')
                  AND next_run_at <= now()
                """).query(PlatformQueries::oldest).single().orElse(null);
    }

    private static Optional<Instant> oldest(ResultSet row, int number) throws SQLException {
        return Optional.ofNullable(row.getObject("oldest", OffsetDateTime.class))
                .map(OffsetDateTime::toInstant);
    }
}
