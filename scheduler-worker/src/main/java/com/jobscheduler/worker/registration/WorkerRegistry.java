package com.jobscheduler.worker.registration;

import com.jobscheduler.common.domain.Worker;
import com.jobscheduler.common.domain.WorkerStatus;
import com.jobscheduler.common.repository.WorkerRepository;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** This process's row in the workers table. */
@Repository
class WorkerRegistry {

    /** Writing the status each time brings back a worker that was thought dead while it could not be reached. */
    private static final String HEARTBEAT = """
            UPDATE workers
            SET last_heartbeat_at = now(),
                status = :status
            WHERE id = :id
            """;

    private static final String STOP = """
            UPDATE workers
            SET last_heartbeat_at = now(),
                status = 'STOPPED',
                stopped_at = now()
            WHERE id = :id
            """;

    private final WorkerRepository workers;
    private final JdbcClient jdbc;

    WorkerRegistry(WorkerRepository workers, JdbcClient jdbc) {
        this.workers = workers;
        this.jdbc = jdbc;
    }

    /** @return the new worker's ID. It is never used again, so a restarted process is a different worker. */
    UUID register(int capacity) {
        return workers.save(new Worker(hostname(), capacity)).getId();
    }

    @Transactional
    void heartbeat(UUID id, WorkerStatus status) {
        jdbc.sql(HEARTBEAT).param("id", id).param("status", status.name()).update();
    }

    @Transactional
    void markStopped(UUID id) {
        jdbc.sql(STOP).param("id", id).update();
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }
}
