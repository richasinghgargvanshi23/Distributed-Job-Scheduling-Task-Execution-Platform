CREATE TABLE dead_letters (
    id          uuid PRIMARY KEY,
    job_id      uuid REFERENCES jobs (id) ON DELETE RESTRICT,
    dispatch_id uuid,
    attempt     integer,
    reason      varchar(40) NOT NULL
        CHECK (reason IN ('ATTEMPTS_EXHAUSTED', 'NON_RETRYABLE', 'DELIVERY_LIMIT', 'MALFORMED_MESSAGE')),
    detail      varchar(4000),
    raw_message text,
    created_at  timestamptz NOT NULL DEFAULT now(),
    resolved_at timestamptz,
    resolved_by uuid REFERENCES users (id),
    resolution  varchar(20) CHECK (resolution IN ('REQUEUED', 'JOB_DELETED')),
    CONSTRAINT uq_dead_letters_dispatch UNIQUE (job_id, dispatch_id),
    CONSTRAINT ck_dead_letters_resolved
        CHECK (num_nonnulls(resolved_at, resolved_by, resolution) IN (0, 3))
);

CREATE INDEX ix_dead_letters_open ON dead_letters (created_at DESC) WHERE resolved_at IS NULL;
