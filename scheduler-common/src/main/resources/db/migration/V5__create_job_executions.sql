CREATE TABLE job_executions (
    id          uuid PRIMARY KEY,
    job_id      uuid        NOT NULL REFERENCES jobs (id) ON DELETE RESTRICT,
    attempt     integer     NOT NULL,
    worker_id   uuid        NOT NULL REFERENCES workers (id),
    status      varchar(20) NOT NULL
        CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'LOST', 'INTERRUPTED')),
    started_at  timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    duration_ms bigint,
    result      jsonb,
    error       varchar(4000),
    CONSTRAINT uq_executions_job_attempt UNIQUE (job_id, attempt),
    CONSTRAINT ck_executions_finished CHECK ((status = 'RUNNING') = (finished_at IS NULL))
);

CREATE INDEX ix_executions_worker ON job_executions (worker_id, started_at DESC);
