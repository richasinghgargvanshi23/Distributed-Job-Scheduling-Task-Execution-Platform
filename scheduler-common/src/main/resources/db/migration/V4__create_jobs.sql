CREATE TABLE jobs (
    id                       uuid PRIMARY KEY,
    owner_id                 uuid         NOT NULL REFERENCES users (id),
    schedule_id              uuid REFERENCES job_schedules (id) ON DELETE SET NULL,
    scheduled_for            timestamptz,
    name                     varchar(150) NOT NULL,
    type                     varchar(50)  NOT NULL,
    payload                  jsonb        NOT NULL,
    priority                 smallint     NOT NULL DEFAULT 5 CHECK (priority BETWEEN 0 AND 9),
    status                   varchar(20)  NOT NULL
        CHECK (status IN ('SCHEDULED', 'QUEUED', 'RUNNING', 'RETRY_WAIT',
                          'SUCCEEDED', 'DEAD', 'CANCELLED')),
    next_run_at              timestamptz  NOT NULL,
    timeout_seconds          integer      NOT NULL DEFAULT 300
        CHECK (timeout_seconds BETWEEN 1 AND 900),

    attempt                  integer      NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    max_attempts             integer      NOT NULL DEFAULT 3 CHECK (max_attempts BETWEEN 1 AND 20),
    attempt_limit            integer      NOT NULL,
    backoff_initial_ms       bigint       NOT NULL DEFAULT 1000 CHECK (backoff_initial_ms >= 0),
    backoff_multiplier       numeric(4, 2) NOT NULL DEFAULT 2.00
        CHECK (backoff_multiplier BETWEEN 1 AND 10),
    backoff_max_ms           bigint       NOT NULL DEFAULT 300000,

    idempotency_key          varchar(200),
    request_hash             char(64),
    concurrency_key          varchar(200),

    dispatch_id              uuid,
    queued_at                timestamptz,
    published_at             timestamptz,
    worker_id                uuid REFERENCES workers (id),
    lease_expires_at         timestamptz,
    deadline_at              timestamptz,

    result                   jsonb,
    last_error               varchar(4000),
    correlation_id           varchar(100) NOT NULL,
    started_at               timestamptz,
    finished_at              timestamptz,
    created_at               timestamptz  NOT NULL DEFAULT now(),
    updated_at               timestamptz  NOT NULL DEFAULT now(),
    version                  bigint       NOT NULL DEFAULT 0,
    deleted_at               timestamptz,
    deleted_by               uuid REFERENCES users (id),

    CONSTRAINT uq_jobs_schedule_firing UNIQUE (schedule_id, scheduled_for),
    CONSTRAINT ck_jobs_backoff CHECK (backoff_max_ms >= backoff_initial_ms),
    CONSTRAINT ck_jobs_attempts CHECK (attempt <= attempt_limit),
    CONSTRAINT ck_jobs_idempotency_hash
        CHECK (idempotency_key IS NULL OR request_hash IS NOT NULL),
    CONSTRAINT ck_jobs_queued
        CHECK (status <> 'QUEUED' OR (dispatch_id IS NOT NULL AND queued_at IS NOT NULL)),
    CONSTRAINT ck_jobs_running
        CHECK ((status = 'RUNNING')
               = (num_nonnulls(worker_id, lease_expires_at, deadline_at) = 3)),
    CONSTRAINT ck_jobs_not_running
        CHECK (status = 'RUNNING'
               OR num_nonnulls(worker_id, lease_expires_at, deadline_at) = 0),
    CONSTRAINT ck_jobs_deleted
        CHECK (num_nonnulls(deleted_at, deleted_by) IN (0, 2)
               AND (deleted_at IS NULL OR status IN ('SUCCEEDED', 'DEAD', 'CANCELLED')))
);

CREATE UNIQUE INDEX uq_jobs_idempotency ON jobs (owner_id, idempotency_key)
    WHERE deleted_at IS NULL;

CREATE INDEX ix_jobs_due ON jobs (priority DESC, next_run_at, id)
    WHERE status IN ('SCHEDULED', 'RETRY_WAIT');
CREATE INDEX ix_jobs_queued ON jobs (queued_at) WHERE status = 'QUEUED';
CREATE INDEX ix_jobs_running_lease ON jobs (lease_expires_at) WHERE status = 'RUNNING';
CREATE UNIQUE INDEX uq_jobs_running_concurrency_key ON jobs (owner_id, concurrency_key)
    WHERE status = 'RUNNING' AND concurrency_key IS NOT NULL;
CREATE INDEX ix_jobs_owner_created ON jobs (owner_id, created_at DESC)
    WHERE deleted_at IS NULL;
