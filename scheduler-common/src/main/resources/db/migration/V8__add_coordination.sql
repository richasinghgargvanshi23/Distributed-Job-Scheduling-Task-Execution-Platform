-- The current turn of each housekeeping task. A pass that belongs to an older turn may no longer change anything.
CREATE TABLE housekeeping_turns (
    task       varchar(50) PRIMARY KEY,
    turn       bigint      NOT NULL,
    started_at timestamptz NOT NULL DEFAULT now()
);

-- For dispatching at most one job of each concurrency key: whether the key is in use, and which job is next.
CREATE INDEX ix_jobs_key_in_use ON jobs (owner_id, concurrency_key)
    WHERE status IN ('QUEUED', 'RUNNING') AND concurrency_key IS NOT NULL;
CREATE INDEX ix_jobs_key_waiting ON jobs (owner_id, concurrency_key, priority DESC, next_run_at, id)
    WHERE status IN ('SCHEDULED', 'RETRY_WAIT') AND concurrency_key IS NOT NULL;
