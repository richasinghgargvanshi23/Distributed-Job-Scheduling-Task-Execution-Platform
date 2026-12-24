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
