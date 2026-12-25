# Database design

> This document describes the platform as it is implemented. [roadmap.md](roadmap.md) lists the tests that verify it.

PostgreSQL 18 holds all durable state. Flyway owns the schema and Hibernate only validates it.

The migrations are in `scheduler-common/src/main/resources/db/migration`, beside the entities that must match them. Only the control plane includes Flyway, so only it runs them; several control planes starting together migrate once. A worker checks the schema at startup and stops if it is missing or does not match, so start the control plane first.

## Relationships

```mermaid
erDiagram
    users ||--o{ jobs : owns
    users ||--o{ job_schedules : owns
    job_schedules |o--o{ jobs : creates
    jobs ||--o{ job_executions : "is attempted by"
    workers ||--o{ job_executions : runs
    jobs |o--o{ dead_letters : "ends in"
```

A **job** is one unit of work, an **execution** is one attempt at it, and a **schedule** is a template that creates jobs.

## Schema

```sql
CREATE TABLE users (
    id            uuid PRIMARY KEY,
    username      varchar(50)  NOT NULL,
    email         varchar(254) NOT NULL,
    password_hash varchar(100) NOT NULL,
    role          varchar(20)  NOT NULL CHECK (role IN ('USER', 'ADMIN')),
    enabled       boolean      NOT NULL DEFAULT true,
    created_at    timestamptz  NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX uq_users_username ON users (lower(username));
CREATE UNIQUE INDEX uq_users_email ON users (lower(email));

CREATE TABLE workers (
    id                uuid PRIMARY KEY,
    hostname          varchar(255) NOT NULL,
    capacity          integer      NOT NULL CHECK (capacity > 0),
    status            varchar(20)  NOT NULL
        CHECK (status IN ('ACTIVE', 'DRAINING', 'STOPPED', 'DEAD')),
    started_at        timestamptz  NOT NULL DEFAULT now(),
    last_heartbeat_at timestamptz  NOT NULL DEFAULT now(),
    stopped_at        timestamptz
);

CREATE INDEX ix_workers_live ON workers (last_heartbeat_at)
    WHERE status IN ('ACTIVE', 'DRAINING');

CREATE TABLE job_schedules (
    id               uuid PRIMARY KEY,
    owner_id         uuid         NOT NULL REFERENCES users (id),
    name             varchar(100) NOT NULL,
    cron_expression  varchar(120),
    interval_seconds integer CHECK (interval_seconds >= 10),
    timezone         varchar(60)  NOT NULL DEFAULT 'UTC',
    job_template     jsonb        NOT NULL,
    overlap_policy   varchar(20)  NOT NULL DEFAULT 'SKIP'
        CHECK (overlap_policy IN ('ALLOW', 'SKIP')),
    misfire_policy   varchar(20)  NOT NULL DEFAULT 'FIRE_ONCE'
        CHECK (misfire_policy IN ('FIRE_ONCE', 'SKIP')),
    enabled          boolean      NOT NULL DEFAULT true,
    next_fire_at     timestamptz,
    last_fired_at    timestamptz,
    version          bigint       NOT NULL DEFAULT 0,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    updated_at       timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_schedules_owner_name UNIQUE (owner_id, name),
    CONSTRAINT ck_schedules_trigger CHECK (num_nonnulls(cron_expression, interval_seconds) = 1),
    CONSTRAINT ck_schedules_next_fire CHECK (NOT enabled OR next_fire_at IS NOT NULL)
);

CREATE INDEX ix_schedules_due ON job_schedules (next_fire_at) WHERE enabled;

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
CREATE INDEX ix_jobs_key_in_use ON jobs (owner_id, concurrency_key)
    WHERE status IN ('QUEUED', 'RUNNING') AND concurrency_key IS NOT NULL;
CREATE INDEX ix_jobs_key_waiting ON jobs (owner_id, concurrency_key, priority DESC, next_run_at, id)
    WHERE status IN ('SCHEDULED', 'RETRY_WAIT') AND concurrency_key IS NOT NULL;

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
    resolution  varchar(20) CHECK (resolution IN ('REQUEUED', 'DISMISSED', 'JOB_DELETED')),
    CONSTRAINT uq_dead_letters_dispatch UNIQUE (job_id, dispatch_id),
    CONSTRAINT ck_dead_letters_resolved
        CHECK (num_nonnulls(resolved_at, resolved_by, resolution) IN (0, 3))
);

CREATE INDEX ix_dead_letters_open ON dead_letters (created_at DESC) WHERE resolved_at IS NULL;

CREATE TABLE housekeeping_turns (
    task       varchar(50) PRIMARY KEY,
    turn       bigint      NOT NULL,
    started_at timestamptz NOT NULL DEFAULT now()
);
```

## Constraints that protect correctness

| Constraint | Guarantee |
|---|---|
| `uq_jobs_idempotency` | Repeating a submission does not create a second job while the first is not deleted |
| `uq_jobs_schedule_firing` | A schedule creates at most one job for each planned time |
| `uq_jobs_running_concurrency_key` | An owner's jobs that share a key never run together |
| `uq_executions_job_attempt` | One execution row for each attempt |
| `uq_dead_letters_dispatch` | Recording a dead letter is idempotent |
| `ck_jobs_running`, `ck_jobs_not_running` | A job has a worker, lease and deadline exactly when it is running |
| `ck_jobs_attempts` | A job cannot exceed its attempt limit |
| `ck_jobs_deleted` | Only a finished job can be deleted, and a deleted job cannot run again |
| `ON DELETE RESTRICT` on executions and dead letters | A job row with history cannot be removed, even by manual SQL |

These hold even if application code has a defect.

## Deleting jobs

Deleting a job is a soft delete. It hides the job from its owner and keeps the audit trail.

```sql
-- name: softDelete
UPDATE jobs
SET deleted_at = now(),
    deleted_by = :ownerId,
    updated_at = now()
WHERE id = :jobId
  AND owner_id = :ownerId
  AND deleted_at IS NULL
  AND status IN ('SUCCEEDED', 'DEAD', 'CANCELLED');
```

| Data | After deletion |
|---|---|
| Job row, payload and result | Kept; visible to administrators only |
| Executions | Kept unchanged |
| Dead letters | Kept; open ones are resolved as `JOB_DELETED` in the same transaction |
| Idempotency key | Released, so the owner can use it again |
| Schedule firing (`schedule_id`, `scheduled_for`) | Still reserved, so the schedule cannot create that job again |

Deletion therefore does not erase data. There is no purge feature: rows accumulate, and removing personal data from a payload needs a separate, deliberate process.

## Data access

- **User-facing reads and edits** use JPA. Edits to a job first lock its row.
- **Ownership** is part of the condition in every query that acts for a user, so a mistake in a controller cannot expose another user's job.
- **State changes** use native SQL, because each is a single conditional statement. They take part in the same transactions as JPA work.
- **No hard delete:** the job, execution and dead-letter repositories do not offer a delete or save method.
- **References are plain IDs** rather than JPA associations. The foreign keys enforce them, and no query is triggered by reading an entity.
- **IDs** are UUID version 7, which are time-ordered and so keep index inserts local.
- **Read timeout:** a query that gets no answer for 15 seconds fails, so a stalled database cannot block requests indefinitely.
- **Time:** both applications run in UTC, and new jobs take their default run time from the database clock.

## Design notes

- **`attempt_limit` and `max_attempts`:** `max_attempts` is the user's setting. `attempt_limit` starts equal to it, a requeue sets it to `attempt + max_attempts`, and a shutdown that interrupts the job raises it by one. The `attempt` counter never goes backwards, which fencing depends on.
- **`version`:** used for optimistic locking of user edits to jobs and schedules. Scheduler and worker updates do not change it, because they rely on conditional updates and row locks.
- **`dispatch_id`, `queued_at`, `published_at`:** make the jobs table an outbox. `QUEUED` without `published_at` means that a message is owed; see [T4 and T9](execution-model.md#t4-confirm).
- **`housekeeping_turns`:** one row for each housekeeping task, with the number of its latest pass. A change is made only while its pass is still the latest; see [Housekeeping](execution-model.md#housekeeping). The number is kept here and not in Redis, because Redis could lose it and start again from 1.
- **`ix_jobs_key_in_use`, `ix_jobs_key_waiting`:** tell the dispatcher whether a concurrency key is free and which job is next. The guarantee itself is `uq_jobs_running_concurrency_key`.
- **Dead letters without a job** have an ID derived from the message content, so that a repeated delivery does not add a row.
- **`resolution`:** `REQUEUED` and `DISMISSED` are decisions of an administrator, `JOB_DELETED` follows from the owner deleting the job. Migration V7 added `DISMISSED`, without which the dead letter of a malformed message could never be closed.
- **`next_fire_at`:** always in the future after a firing, and empty while a schedule is paused.
- **`job_template`:** stores every setting, including defaults, so that a later change of a default does not alter existing schedules.
- **`request_hash`:** SHA-256 of the request after sorting fields and filling in defaults, used to detect an idempotency key reused with different content.
- **Nullable unique columns:** PostgreSQL treats nulls as distinct, so jobs without an idempotency key or schedule are unaffected by those constraints.
- **Deleting a schedule** keeps its jobs and clears their `schedule_id`.
- **`duration_ms`:** the time the handler took, measured by the worker. It does not include waiting for the database, so it can be shorter than `finished_at` minus `started_at`. It is empty if the control plane ended the attempt.
- **Workers are never deleted by the application,** so execution history keeps its references.
- **Size limits:** the API accepts payloads up to 64 KB, and every job type keeps its result far smaller; an HTTP response body is cut off after 32 KB.
- **`ix_jobs_due`** is a partial index: it contains only jobs in `SCHEDULED` or `RETRY_WAIT`, so running and finished jobs are not in it. It follows the dispatcher's sort order of priority, run time and ID, so the dispatcher can read candidates in the order it needs. The query keeps only those whose run time has come, and stops at the configured batch size, 100 by default, or earlier if the limit of queued jobs is reached.
