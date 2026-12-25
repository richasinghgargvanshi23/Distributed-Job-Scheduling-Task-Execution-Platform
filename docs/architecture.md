# System architecture

> This document describes the platform as it is implemented. [roadmap.md](roadmap.md) lists the tests that verify it.

## Purpose

The platform accepts jobs over a REST API, decides when each should run, distributes them to independent worker processes, and records every attempt. It is designed to stay correct when messages are duplicated, workers crash and infrastructure restarts.

## Overview

```mermaid
flowchart LR
    Client -->|"HTTP + JWT"| CP

    subgraph CP["Control plane (1..n instances)"]
        API[REST API and security]
        SCH[Schedule firing]
        DSP[Dispatcher]
        REC[Recovery]
        DLC[Dead-letter consumer]
    end

    subgraph W["Workers (1..n processes)"]
        CON[Consumer]
        EXE[Execution engine]
        HB[Heartbeat and lease renewal]
    end

    CP --> PG[(PostgreSQL)]
    W --> PG
    DSP -->|publish with confirm| MQ[[RabbitMQ]]
    MQ -->|manual ack| CON
    MQ -->|dead letters| DLC
    CP --> RD[(Redis)]
    PROM[Prometheus] -->|scrape| CP
    PROM -->|scrape| W
    PROM -->|scrape| MQ
    GRAF[Grafana] --> PROM
```

**PostgreSQL is the only source of truth for job state.** A RabbitMQ message is a hint that a job is ready; it never grants the right to execute it. That right comes from an atomic claim in PostgreSQL. Losing, delaying or duplicating a message therefore cannot corrupt a job.

| Service | Used for | Effect if unavailable |
|---|---|---|
| PostgreSQL | Job state, claims, leases, history | API returns 503, workers stop claiming, nothing is lost |
| RabbitMQ | Pushing work to workers, priority, back-pressure | Jobs wait in PostgreSQL until it returns |
| Redis | Login rate limiting, housekeeping lock | No login limits, less efficient housekeeping; jobs keep running |

## Modules

| Module | Type | Responsibility |
|---|---|---|
| `scheduler-common` | Library | Entities, state rules, repositories, message contract, backoff calculation |
| `scheduler-control-plane` | Application | API, security, scheduling, dispatch, recovery, dead letters, migrations |
| `scheduler-worker` | Application | Consuming, claiming, executing, lease renewal, job handlers |
| `scheduler-e2e-tests` | Tests | Starts and kills real control-plane and worker processes, and runs the Compose deployment |

The control plane and worker depend on `scheduler-common` and never on each other. Only the control plane runs Flyway migrations.

### Component map

| Component | Location | Role |
|---|---|---|
| API layer | control-plane `auth`, `job`, `schedule`, `worker`, `deadletter` | Validation, ownership checks, DTO mapping |
| Job management service | control-plane `job` | Job lifecycle operations requested by users |
| Scheduling engine | control-plane `schedule`, `dispatch` | Turns schedules into jobs and due jobs into messages |
| Queue management | common `messaging`, control-plane `dispatch`, `deadletter` | Topology, publishing, confirms, dead letters |
| Worker management | control-plane `worker`, worker `registration` | Registration, heartbeat, failure detection |
| Execution engine | worker `consumer`, `execution`, `handler` | Claim, run, renew leases, time out, record |
| Failure recovery | control-plane `recovery` | Expired leases, undelivered dispatches, dead workers |
| Coordination | control-plane `coordination` | One instance at a time does the housekeeping; a stale one changes nothing |
| Authentication | control-plane `auth` | Registration, login, JWT, roles |
| Observability | control-plane `monitoring`, both applications, `monitoring/` | Metrics, health, structured logs, statistics API, Prometheus and Grafana configuration |

## Technology choices

Versions were checked on 2026-12-23 against the sources listed.

| Technology | Version | Evidence |
|---|---|---|
| Java | 21 | [Spring Boot system requirements](https://docs.spring.io/spring-boot/system-requirements.html): Java 17 to 27 |
| Spring Boot | 4.2.1 | Newest stable release on Maven Central |
| Maven | 3.10.3 through the wrapper | Spring Boot requires 3.6.3 or later |
| Spring Framework / Security / AMQP | 7.1.1 / 7.2.1 / 4.2.1 | Managed by Spring Boot 4.2.1 |
| Hibernate / PostgreSQL driver | 7.4.18 / 42.7.15 | Managed by Spring Boot 4.2.1 |
| Flyway | 12.11.0 | Managed by Spring Boot 4.2.1 |
| JUnit / Mockito / Testcontainers | 6.1.3 / 5.24.0 / 2.0.5 | Managed by Spring Boot 4.2.1 |
| springdoc-openapi | 3.3.0 | Its published parent POM is Spring Boot 4.2.0 |
| PostgreSQL | 18.7 | Newest major version [verified by Flyway](https://documentation.red-gate.com/fd/postgresql-database-277579325.html); 19 is not yet listed |
| RabbitMQ | 4.4.2 | Supported release; behaviour taken from the [4.4 documentation](https://www.rabbitmq.com/docs/quorum-queues) |
| Redis | 8.12.2 | Supported release |
| Prometheus / Grafana | 3.17.0 / 13.4.1 | Published container images |

JUnit 6 keeps the Jupiter programming model introduced by JUnit 5 (`org.junit.jupiter.api`). Each library is added to a module in the phase that first uses it, so an application never needs infrastructure it does not use yet. That phase also tests the integration, because published compatibility is only a starting point.

## Key decisions

**Two applications rather than many services.** Workers need to scale and fail independently of the API. The remaining components share data and transactions, so splitting them would add network failure modes without a benefit.

**Workers connect directly to PostgreSQL.** Claiming is a single atomic statement. Putting an API in front of it would add a hop that can fail between the claim and the response. The cost is schema coupling, contained in `scheduler-common`.

**Workers do not use Redis.** An earlier version of this design published each worker's live load there. PostgreSQL already knows exactly which jobs a worker holds, so a second, less reliable copy would add a dependency and no information.

**The jobs table is the outbox.** A database commit and a broker publish cannot be made atomic. The dispatcher commits the intent to publish first, and a sweeper finds any dispatch the broker never confirmed.

**Delays and retries live in PostgreSQL.** They remain queryable, editable and cancellable, and they survive the loss of the broker.

**Quorum queue rather than classic queue.** In RabbitMQ 4.4, quorum queues provide strict priorities (32 levels), at-least-once dead-lettering, a delivery limit for poison messages, and an acknowledgement timeout. With one broker node the queue has a single member, so this choice does not provide high availability.

**A Redis lock is never relied on for correctness.** A lock with a TTL can expire while its holder is paused. It only avoids redundant housekeeping. What stops a stale holder is a turn number in PostgreSQL, checked in the same transaction as each change. The number is not kept in Redis, which could lose it in a restart and hand out old numbers again.

**A unique index enforces concurrency keys.** It holds whatever the dispatcher, the broker or a worker does. Selecting only one job of each key for dispatch is an optimization on top of it: it keeps waiting jobs in priority order and out of the queue.

## Security design

- Passwords are hashed with BCrypt at strength 12 and are never logged or returned.
- Every path is denied unless a rule allows it. Within the API, only registration and login are open.
- Access tokens are JWTs signed with HMAC-SHA256 and last 30 minutes by default. The signing key comes from the environment, and startup fails if it is missing or shorter than 32 bytes. Only the control plane has it.
- A token is accepted only with the expected algorithm, signature, issuer and expiry, allowing 60 seconds of clock difference.
- Failed logins give the same response, and hash a password, whether or not the account exists.
- Registration is open by default, and `REGISTRATION_ENABLED=false` closes it. Login and existing accounts are not affected.
- There are two roles, `USER` and `ADMIN`. Registration always creates a `USER`. The first administrator is created from environment variables if none exists; an existing user is never promoted.
- Users can reach only their own jobs and schedules. A request for someone else's returns 404, so identifiers cannot be probed.
- Administrators can read every job and schedule, including deleted jobs, but only the owner can change, cancel or delete one.
- Login and registration attempts are rate limited through Redis. If Redis is down, they stay available without limits and a warning is logged.
- Limits use the address of the direct connection, because a caller can forge headers. Only if `TRUSTED_PROXY` names one IPv4 address, and the connection comes from it, does a single valid `CF-Connecting-IP` header count instead. `X-Forwarded-For` is never read. IPv6 addresses are counted per /64 network, because one customer usually has a whole one.
- `HTTP_REQUEST` jobs call only public addresses: no private, loopback, link-local or reserved ones, and no cloud metadata services. They do not follow redirects or use a proxy.
- A host name is resolved once for each connection, and the connection goes to the very addresses that were checked. A DNS server that changes its answer in between (DNS rebinding) gains nothing.
- `HTTP_JOB_ALLOWED_HOSTS` sets an optional host allowlist, which applies in addition to the address check.
- Unexpected errors reach a job's owner only as the name of the exception. The details are in the worker's log.
- No job type runs shell commands or user-supplied code.

## Observability design

Prometheus reads both applications and RabbitMQ every 5 seconds, and Grafana shows the result in four [dashboards](deployment.md#dashboards). It finds the instances through Docker's DNS, so scaled workers need no configuration.

The control plane reports at `/actuator/prometheus` on its management port:

| Metric | Labels | Meaning |
|---|---|---|
| `jobscheduler_jobs_submitted_total` | `type` | Jobs submitted through the API; a repeated idempotency key does not count |
| `jobscheduler_schedule_firings_total` | `result`: `fired`, `missed`, `overlapped` | Due schedules; the last two were skipped as their policies demand |
| `jobscheduler_dispatch_messages_total` | `outcome`: `confirmed`, `unroutable`, `rejected`, `timed_out`, `not_sent` | Messages by the broker's answer |
| `jobscheduler_dispatch_recovered_total` | | Jobs returned to `SCHEDULED` after a lost dispatch |
| `jobscheduler_jobs_recovered_total` | `attempt`: `lost`, `timed_out` | Running jobs taken away from their worker |
| `jobscheduler_workers_died_total` | | Workers marked `DEAD` |
| `jobscheduler_dead_letters_total` | `reason` | Dead letters recorded by this process |
| `jobscheduler_housekeeping_passes_total` | `task`, `result`: `completed`, `skipped`, `lost` | Housekeeping passes; `skipped` means that another instance was busy with it |
| `jobscheduler_jobs` | `status`: `scheduled`, `queued`, `running`, `retry_wait` | Unfinished jobs of the platform |
| `jobscheduler_jobs_oldest_due_seconds` | | How long the oldest due job has waited to be dispatched |
| `jobscheduler_workers` | `status`: `active`, `draining` | Live workers according to their heartbeat |
| `jobscheduler_dead_letters_open` | | Dead letters that need a decision |
| `jobscheduler_dependency_up` | `dependency`: `postgresql`, `rabbitmq`, `redis` | 1 if this instance reaches it |

The last five are gauges about the whole platform. Each instance reads them from the database every 5 seconds, not on each scrape, so a slow database does not hold up the other metrics. All instances report the same numbers, so queries use `max` and not `sum`. During a database outage they have no value rather than an outdated one.

Each worker reports at the same path on its port:

| Metric | Labels | Meaning |
|---|---|---|
| `jobscheduler_executions_seconds` | `type`, `outcome`: `succeeded`, `failed`, `timed_out`, `interrupted`, `discarded` | Histogram of the duration of attempts |
| `jobscheduler_executions_retries_total` | `type` | Attempts after a job's first |
| `jobscheduler_jobs_start_delay_seconds` | | Histogram of the time from when a job was due until it was claimed |
| `jobscheduler_dead_letters_total` | `reason` | Dead letters recorded by this process |
| `jobscheduler_worker_messages_total` | `result`: `claimed`, `outdated`, `key_busy` | Messages by what became of them |
| `jobscheduler_worker_ready` | | 1 while the worker takes jobs |
| `jobscheduler_worker_slots`, `jobscheduler_worker_slots_busy` | | Capacity and jobs in progress |
| `jobscheduler_worker_slots_stuck` | | Jobs that go on after their timeout |
| `jobscheduler_worker_leases_lost_total` | | Running jobs that were taken away |
| `jobscheduler_worker_leases_uncertain_total` | | Jobs with a concurrency key that the worker stopped because it could not renew their lease |

Both also have the standard JVM, HTTP, connection pool and RabbitMQ client metrics. Queue depth and consumers come from RabbitMQ's own Prometheus endpoint.

Counters exist with the value 0 from the start. Otherwise `rate()` would miss the first event, because it sees no increase when a series begins at 1.

A worker's log lines carry `jobId`, `attempt`, `workerId` and the `correlationId` of the request that submitted the job.

A worker is ready when it reaches PostgreSQL and RabbitMQ and all its consumers are active. It is not ready while it shuts down, or while every slot is stuck.

The control plane's readiness depends on PostgreSQL only, because the API and the schedules work without RabbitMQ and Redis. Its `/actuator/health` covers all three, so it reports `DOWN` during a broker outage while the application stays ready.

Both applications write structured JSON logs in the `prod` profile. Job and user identifiers appear in logs but not as metric labels, which keeps metric cardinality bounded. A job type that a worker does not know is reported as `unknown`.

## Known limitations of the design

- **Execution is at least once.** A handler's external side effect can happen twice if a worker dies after performing it and before recording the result. See [execution-model.md](execution-model.md#delivery-guarantee).
- **Java cannot forcibly stop a thread.** A handler that ignores interruption keeps its worker slot until it returns. The job itself is given to another worker 60 seconds after its timeout.
- **A concurrency key cannot stop work that has left the platform.** Two cases remain in which an old attempt may still have effects while the next job runs: a handler that ignores its interrupt, and an external system that goes on processing a request after the connection was closed.
- **Jobs with one key start up to about a second apart,** because the dispatcher looks for the next one once a second.
- **Recovery from a crash takes about a minute,** because a lease has to run out first. A shorter lease would react faster, but would take jobs away from workers after shorter interruptions.
- **A cron time inside a daylight-saving change** is skipped in spring and fires twice in autumn. `UTC` avoids both.
- **Strict priority can starve low-priority jobs** under sustained high-priority load. The age of the oldest due job is exposed as a metric.
- **Messages of cancelled jobs stay in the queue** until a worker takes and drops them. If no worker runs for hours, messages of abandoned dispatches add up, at most to the queue's limit of 10,000. New dispatches are then refused and repeated until workers return.
- **PostgreSQL, RabbitMQ and Redis run as single instances** in the supplied deployment. It is not a high-availability setup.
- **Tokens cannot be revoked early.** Disabling a user or changing a role takes effect at the next login; an issued token remains valid until it expires.
- **Rate limits count by address.** Users behind the same address share a limit, and behind a proxy other than the one in `TRUSTED_PROXY` that means everyone. Failed logins spread over many addresses are not limited per account.
- **Job payloads are stored unencrypted,** including any HTTP headers, and administrators can read them.
- **`HTTP_REQUEST` jobs are confined by the application, not by the network.** The worker checks every address itself, but its container could reach the databases and the internet. A deployment for untrusted users should also have an outgoing firewall or proxy. Services of the own network that have a public address count as public.
