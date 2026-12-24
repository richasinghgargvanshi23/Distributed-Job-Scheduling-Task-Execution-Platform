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
