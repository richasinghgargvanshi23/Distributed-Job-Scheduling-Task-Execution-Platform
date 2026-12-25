# Distributed Job Scheduling & Task Execution Platform

A Java platform that accepts jobs over a REST API, decides when each one should run, and executes them on independent worker processes. It is designed to stay correct when workers crash, messages are duplicated and infrastructure restarts.

**Built with** Java 21, Spring Boot, PostgreSQL, RabbitMQ, Redis, Docker Compose, Prometheus and Grafana

[Features](#key-features) · [Architecture](#architecture) · [How it works](#how-it-works) · [Engineering highlights](#engineering-highlights) · [Getting started](#getting-started) · [API](#api) · [Tests](#build-and-test) · [Documentation](#documentation)

## Screenshots

![Job processing and retries](docs/images/jobs-dashboard.png)

The Jobs dashboard shows the five demo jobs, including one deliberately failed attempt followed by a successful retry. The 78 open dead letters were pre-existing records and were not created by this demonstration. The 83.4% success rate includes the deliberate failure.

![Worker utilization](docs/images/workers-dashboard.png)

The Workers dashboard shows two active workers processing jobs, with a combined capacity of eight execution slots.

## Overview

Clients submit jobs to run immediately, after a delay, at a given time, or repeatedly on a cron or interval schedule. A **control plane** stores and dispatches them, and any number of **workers** share the execution. Every attempt is recorded with its worker, duration and result or error.

Four job types are included: HTTP requests, report generation, data processing, and simulated jobs for demonstrations and tests.

## The problem

Running background work inside a web application, or with a cron entry on one server, is simple until something goes wrong:

- The process crashes halfway, and nobody knows whether the job finished.
- A second server is added, and the same job runs twice.
- A worker that seemed dead comes back and overwrites a newer result.
- The database commits but the message to the queue is lost, so the job never runs.
- A failing job is repeated forever, or not at all.

This project addresses these cases explicitly: with atomic claims, leases, fencing, confirmed publishing, bounded retries and dead letters. Automated tests kill processes and cut connections to verify the recovery.

## Key features

**Scheduling**
- Immediate, delayed and timed jobs, with priorities from 0 to 9
- Recurring schedules by cron expression with time zone, or by fixed interval
- Policies for overlapping and missed firings
- Concurrency keys, which stop related jobs from running at the same time

**Execution**
- Independent workers that can be added and removed while the platform runs
- Timeouts, and retries with exponential backoff and jitter
- Graceful shutdown that returns unfinished jobs to the queue
- Complete execution history for every job

**Reliability**
- Automatic recovery from crashed workers and lost messages
- Dead letters that an administrator can requeue or dismiss
- Idempotent submission with an `Idempotency-Key` header
- Several control planes can run together and take over from each other

**Security**
- JWT authentication, BCrypt password hashing, and `USER` and `ADMIN` roles
- Ownership checks: users can reach only their own jobs and schedules
- Rate limits for login and registration, and `REGISTRATION_ENABLED=false` to close registration
- HTTP jobs call only public addresses. The worker checks every address a host name resolves to and connects only to the addresses it checked, which also prevents DNS rebinding. An optional list limits the allowed hosts
- These are checks in the application, not network-level egress isolation

**Operations**
- Prometheus metrics, four Grafana dashboards, health endpoints and structured JSON logs
- The complete platform starts with one Docker Compose command

## Technology stack

| Area | Technology |
|---|---|
| Language and build | Java 21, Maven (multi-module, with wrapper) |
| Framework | Spring Boot 4.2, Spring Security, Spring Data JPA, Spring AMQP |
| Database | PostgreSQL 18, Flyway migrations, Hibernate and native SQL |
| Messaging | RabbitMQ 4.4 with quorum queues |
| Coordination and rate limits | Redis 8 |
| API documentation | OpenAPI and Swagger UI through springdoc |
| Monitoring | Micrometer, Prometheus, Grafana |
| Testing | JUnit 6, Mockito, AssertJ, Awaitility, Testcontainers |
| Deployment | Docker, Docker Compose |

**Java 21 in the code**
- **Records** for messages, API requests and responses, job payloads and settings
- **A sealed `JobPayload` hierarchy** with one record for each of the four job types
- **Virtual threads** for the network calls of HTTP jobs, so that a timeout can interrupt the waiting worker thread and abort the request

## Architecture

```mermaid
flowchart LR
    Client(["Client"])
    CP["<b>Control plane</b> (1..n instances)<br/>REST API and security<br/>Schedule firing<br/>Dispatcher<br/>Recovery and dead letters"]
    MQ[["RabbitMQ"]]
    W["<b>Workers</b> (1..n processes)<br/>Consumer<br/>Execution engine<br/>Lease renewal and heartbeat"]
    PG[("PostgreSQL")]
    RD[("Redis")]

    Client -->|"HTTP + JWT"| CP
    CP -->|"publish with confirm"| MQ
    MQ -->|"deliver, manual ack"| W
    MQ -.->|"dead letters"| CP
    CP <-->|"job state"| PG
    W <-->|"claim, renew, finish"| PG
    CP <-->|"lock, rate limits"| RD
```

**PostgreSQL is the only source of truth for job state.** A RabbitMQ message is a hint that a job is ready and never grants the right to run it. That right comes from an atomic claim in PostgreSQL, so a lost, late or duplicate message cannot corrupt a job.

| Component | Responsibility | If it is unavailable |
|---|---|---|
| PostgreSQL | Jobs, claims, leases, history | The API returns 503 and workers stop claiming. Committed jobs remain stored and continue after a temporary outage. There is no replication or automated backup, so this does not cover the loss of the database itself |
| RabbitMQ | Delivers work by priority, with back-pressure | Jobs wait in PostgreSQL until it returns |
| Redis | Rate limits and a lock for housekeeping | No rate limits and less efficient housekeeping; jobs keep running |

Prometheus collects metrics from both applications and RabbitMQ, and Grafana displays them. The [architecture document](docs/architecture.md) has the full diagram, the component map and the reasons behind each decision.

### Modules

| Module | Purpose |
|---|---|
| [`scheduler-common`](scheduler-common) | Shared library: entities, repositories, migrations, message contract, payload validation, backoff |
| [`scheduler-control-plane`](scheduler-control-plane) | Application: REST API, security, scheduling, dispatch, recovery, dead letters |
| [`scheduler-worker`](scheduler-worker) | Application: claims and executes jobs, renews leases, reports heartbeats |
| [`scheduler-e2e-tests`](scheduler-e2e-tests) | Tests that run the packaged applications as separate processes and in containers |

[`monitoring`](monitoring) contains the Prometheus configuration and the Grafana dashboards, and the [`Dockerfile`](Dockerfile) builds the images of both applications.

### Database

Flyway manages the schema through versioned migrations, and Hibernate only validates it. There are seven main tables:

| Table | Holds |
|---|---|
| `users` | Accounts, password hashes and roles |
| `workers` | Registered workers, their capacity, status and last heartbeat |
| `job_schedules` | Recurring schedules and the template of the jobs they create |
| `jobs` | Every job with its state, priority, retry settings, lease and result |
| `job_executions` | One row for each attempt, with its worker, duration and result or error |
| `dead_letters` | Jobs that failed for good and messages that could not be processed, with their resolution |
| `housekeeping_turns` | The current turn of each recovery task, which stops a control plane that comes back late |

The [database document](docs/database.md) has the complete schema with its constraints and indexes, the relationship diagram and design notes.

## How it works

```mermaid
sequenceDiagram
    actor C as Client
    participant A as Control plane
    participant P as PostgreSQL
    participant Q as RabbitMQ
    participant W as Worker

    C->>A: Submit a job
    A->>P: Insert as SCHEDULED
    A-->>C: 201 Created
    Note over A,P: Once the job is due
    A->>P: Mark QUEUED with a new dispatch ID
    A->>Q: Publish the job ID and dispatch ID
    Q-->>A: Confirm
    Q->>W: Deliver
    W->>P: Claim: RUNNING, attempt + 1, 60 s lease
    loop Every 15 seconds
        W->>P: Renew the lease
    end
    W->>P: Record the outcome if still the owner
    W-->>Q: Acknowledge
```

1. **Submit.** The job is stored as `SCHEDULED`. Repeating a request with the same idempotency key returns the original job.
2. **Dispatch.** Once a second, each control plane selects due jobs by priority, marks them `QUEUED` and publishes them.
3. **Claim.** A worker takes the job with one conditional update. Outdated and duplicate messages match nothing and are dropped.
4. **Execute.** The worker renews its lease while the job runs, and interrupts the job at its timeout.
5. **Finish.** The job becomes `SUCCEEDED`, waits in `RETRY_WAIT` for its next attempt, or ends as `DEAD` with a dead letter. The message is acknowledged only after the outcome is committed.
6. **Recover.** If a worker crashes, its lease runs out and another worker repeats the job. If a message is lost, the job is dispatched again.

Execution is **at least once**: a job can run again if its worker dies after doing the work but before recording it. At most one outcome is recorded for each attempt. The [execution model](docs/execution-model.md) describes every state, transaction and race.

## Engineering highlights

| Decision | Why |
|---|---|
| **The jobs table is the outbox** | A database commit and a publish cannot be made atomic. The intent to publish is committed first, and a sweeper finds every message the broker never confirmed |
| **`FOR UPDATE SKIP LOCKED` for dispatching** | Several control planes share the work without blocking each other or choosing the same job |
| **Leases with fencing** | A result counts only from the worker and attempt that still own the job, so a worker that returns late cannot overwrite a newer attempt |
| **Constraints enforce the invariants** | Unique indexes guarantee one execution row per attempt, one job per planned firing and one running job per concurrency key, even if application code has a defect |
| **The Redis lock is only an optimization** | A lock can expire while its holder is paused. A turn number in PostgreSQL, checked in the same transaction as each change, stops a holder that comes back late |
| **No transaction stays open during slow work** | Broker calls, Redis calls and job execution all happen outside database transactions |
| **An index that matches the dispatcher's query** | A partial index contains only jobs that wait to run, in the dispatcher's order of priority, run time and ID. Finished jobs are not in it, and each pass selects a limited batch |

Further reading: [key decisions](docs/architecture.md#key-decisions), [race analysis](docs/execution-model.md#race-analysis), [failure scenarios](docs/execution-model.md#failure-scenarios) and [known limitations](docs/architecture.md#known-limitations-of-the-design).

## Getting started

**Requirements**
- Git
- Docker with Compose 2.24 or later
- About 3 GB of free memory and 5 GB of free disk space for Docker. These are the minimum estimates of the [deployment guide](docs/deployment.md#prerequisites), not measured guarantees.
- JDK 21 with `JAVA_HOME` set, only to build, test or run without containers. The Maven Wrapper downloads Maven.

### Get the code and configure it

These commands are for PowerShell:

```powershell
git clone https://github.com/richasinghgargvanshi23/Distributed-Job-Scheduling-Task-Execution-Platform
cd "Distributed-Job-Scheduling-Task-Execution-Platform"
Copy-Item .env.example .env
```

Keep the quotes if your folder has another name: a path with spaces or `&` does not work without them.

**Before you start the platform, open `.env` and set the required secrets:** `DB_PASSWORD`, `REDIS_PASSWORD`, `RABBITMQ_PASSWORD`, `JWT_SECRET` (at least 32 random bytes) and `GRAFANA_ADMIN_PASSWORD`. They are empty in the example, and Compose refuses to start without them. For an administrator account, also set the three `ADMIN_*` values. Never commit `.env`.

Instead of copying the file and choosing secrets yourself, you can use the [commands for PowerShell or Bash](docs/deployment.md#configure) that create `.env` with random ones.

### Run in containers

Build and start everything, with two workers:

```
docker compose up -d --build --wait --scale worker=2
```

| URL | Purpose |
|---|---|
| http://localhost:8080/api/v1 | API |
| http://localhost:3000 | Grafana dashboards; log in as `admin` with `GRAFANA_ADMIN_PASSWORD` from `.env` |
| http://localhost:9090 | Prometheus |

`docker compose down` stops everything and keeps the data. Adding `-v` deletes the data as well.

### Run without containers

Use this during development, or to try the API in Swagger UI. PostgreSQL, Redis and RabbitMQ still run in Docker.

> **Warning:** If the full platform is already running in containers, stop it first. Both setups use the same ports, such as 8080, and the same Compose project and data. Use the same Compose files for stopping as for starting:
>
> | Started with | Stop with |
> |---|---|
> | `docker-compose.yml` only, the normal platform | `docker compose down` |
> | `docker-compose.tunnel.yml` as well, the [public tunnel](docs/deployment.md#public-access-through-a-cloudflare-tunnel) | `docker compose -f docker-compose.yml -f docker-compose.tunnel.yml --profile tunnel down` |
>
> Without `-v`, `down` removes the containers but keeps the named volumes and with them the data of PostgreSQL.

1. Create `.env` [as above](#get-the-code-and-configure-it). If port 5432 is taken, change both `DB_PORT` and `DB_URL`.
2. Start the infrastructure with its ports open to this machine:

```
docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d --wait postgres redis rabbitmq
```

3. [Build](#build-and-test) with `verify`, or with `package` for a build without Docker tests.
4. Start each application in its own terminal from the project root. Start the control plane first, because it creates the schema.

```
java -jar scheduler-control-plane/target/scheduler-control-plane-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev
java -jar scheduler-worker/target/scheduler-worker-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev
```

| URL | Purpose |
|---|---|
| http://localhost:8080/swagger-ui.html | API documentation (`dev` profile only) |
| http://localhost:8081/actuator/health | Control plane health |
| http://localhost:8081/actuator/prometheus | Control plane metrics |
| http://localhost:8082/actuator/health | Worker health |
| http://localhost:15672 | RabbitMQ management; log in with `RABBITMQ_USERNAME` and `RABBITMQ_PASSWORD` |

<details>
<summary><b>Run more instances, or stop one</b></summary>

- **Another worker:** give it its own port with `--server.port=8083`. The workers share the jobs without further setup. Each one runs `WORKER_CAPACITY` jobs at a time, 4 by default.
- **Another control plane:** use `--server.port=8090 --management.server.port=8091`. Both serve the API and share the scheduling and dispatching. If one stops, the other continues.
- **Stop a worker:** press Ctrl+C. It lets its jobs finish for up to 30 seconds and returns the rest to the queue.

</details>

<details>
<summary><b>Troubleshoot an application that stops at startup</b></summary>

| Message | Cause |
|---|---|
| `'url' must start with "jdbc"` | `DB_URL` is not set. Start from the folder that contains `.env`, with the `dev` profile |
| `Could not resolve placeholder 'RABBITMQ_HOST'` | `.env` predates a setting. Compare it with `.env.example` |
| `JWT_SECRET must be set to at least 32 bytes` | `JWT_SECRET` is missing or too short |
| `Schema validation: missing table` | A worker started before the control plane created the schema |

The [deployment guide](docs/deployment.md#troubleshooting) covers problems with the containers.

</details>

### Configuration

Settings come from environment variables; [.env.example](.env.example) lists them.

| Profile | Behaviour |
|---|---|
| none | Safe defaults: Swagger UI disabled |
| `dev` | Listens on loopback only, enables Swagger UI, reads `.env` from the working directory |
| `prod` | Safe defaults with JSON logs. The containers use it |

## Build and test

| Shell | Command |
|---|---|
| PowerShell or Command Prompt | `.\mvnw.cmd clean verify` |
| Git Bash, Linux, macOS | `./mvnw clean verify` |

`verify` runs all tests and needs a running Docker. `test` runs only the unit tests and does not need Docker.

The final full verification run, on 25 December 2026, executed 813 test cases on the final source code without a failure, error or skipped test. It took 23 minutes on a laptop with JDK 21.0.13; the time on your machine will differ. The [roadmap](docs/roadmap.md) also records an earlier run of 24 December with 700 cases. The number counts executed cases: a parameterized test method counts once for each set of inputs, so there are fewer test methods than cases.

| Level | Executed cases | What they use |
|---|---|---|
| Unit | 246 | No infrastructure |
| Integration | 530 | PostgreSQL, Redis and RabbitMQ in temporary containers |
| End to end | 37 | 16 run the packaged applications as separate processes, including killed processes and cut connections. 7 run the complete Compose deployment. 14 check the deployment configuration without starting the platform |

The [roadmap](docs/roadmap.md#required-test-scenarios) shows which tests verify each failure scenario.

## API

All paths start with `/api/v1`, and every endpoint except registration and login needs a token.

| Area | Endpoints |
|---|---|
| Accounts | `POST /auth/register`, `POST /auth/login`, `GET /auth/me` |
| Jobs | `POST`, `GET /jobs` · `GET`, `PATCH`, `DELETE /jobs/{id}` · `POST /jobs/{id}/cancel` · `GET /jobs/{id}/executions` |
| Schedules | `POST`, `GET /schedules` · `GET`, `PATCH`, `DELETE /schedules/{id}` · `POST /schedules/{id}/pause`, `/resume` · `POST /schedules/preview` |
| Administration | `GET /workers`, `/workers/{id}`, `/queues`, `/stats` · `GET /dead-letters`, `/dead-letters/{id}` · `POST /dead-letters/{id}/requeue`, `/dismiss` |

The [API document](docs/api.md) lists all rules, responses and error codes. Swagger UI offers the same endpoints interactively in the `dev` profile.

### Submit a first job

1. In Swagger UI, call `POST /api/v1/auth/register` and then `POST /api/v1/auth/login`.
2. Paste the returned `accessToken` into **Authorize**.
3. Call `POST /api/v1/jobs` with this body:

```json
{ "name": "First job", "type": "DATA_PROCESSING", "payload": { "records": 1000, "seed": 42 }, "delaySeconds": 30 }
```

The job stays `SCHEDULED` for 30 seconds, while it can be edited or cancelled. After its scheduled time, the job is dispatched to an available worker and passes through `QUEUED` and `RUNNING` to `SUCCEEDED`. `GET /api/v1/jobs/{id}` shows its status and result. Without a running worker it stays `QUEUED`.

With the containers, use the [PowerShell example](docs/deployment.md#use) instead.

### Create a recurring job

Call `POST /api/v1/schedules`:

```json
{
  "name": "every-ten-seconds",
  "intervalSeconds": 10,
  "job": { "type": "DATA_PROCESSING", "payload": { "records": 1000, "seed": 42 } }
}
```

`GET /api/v1/jobs?scheduleId={id}` lists the jobs it has created. By default a schedule skips a firing while its previous job is unfinished; `"overlapPolicy": "ALLOW"` creates a job regardless.

<details>
<summary><b>See retries, timeouts and crash recovery in action</b></summary>

`SIMULATED` jobs show how the platform reacts to problems. They are enabled in the `dev` profile, and in the containers through `.env.example`.

| Payload | What happens |
|---|---|
| `{ "durationMs": 60000 }` | Runs for a minute. Submit several to see workers share them. Stop a worker early on to see its job start again on another |
| `{ "durationMs": 0, "failUntilAttempt": 3 }` | Fails twice, waits a little longer each time, then succeeds |
| `{ "durationMs": 0, "failUntilAttempt": 100 }` | Ends as `DEAD` after three attempts |
| `{ "durationMs": 60000 }` with `"timeoutSeconds": 5` beside `payload` | Is interrupted after 5 seconds in each of three attempts, then ends as `DEAD` |

![Automatic retry execution history](docs/images/job-execution-history.png)

This execution demonstrates automatic retry: attempt 1 failed deliberately, and attempt 2 succeeded. This is a retry demonstration, not a worker-crash recovery demonstration.

**A crash:** start two workers without containers and submit the 60-second job. End the worker that runs it with `Stop-Process -Id <pid> -Force` in PowerShell; its first log line contains the process ID. The attempt then becomes `LOST`, the worker `DEAD`, and the job starts again on the other worker. Expect this to take about a minute. That is an estimate from the settings, not a measurement: a lease lasts 60 seconds and is renewed every 15, and expired leases are looked for every 10 seconds. The actual time varies with the moment of the crash, the load and the free workers.

**Concurrency keys:** submit the job `{ "durationMs": 20000 }` three times with the same `"concurrencyKey"`. Only one of them is `RUNNING` at any moment, however many workers there are.

**Dead letters:** as administrator, list them with `GET /api/v1/dead-letters`, then requeue or dismiss one.

</details>

## Monitoring and deployment

Docker Compose starts Prometheus and Grafana with the platform. Grafana loads four dashboards:

| Dashboard | Shows |
|---|---|
| Jobs | Running and waiting jobs, outcomes, retries, dead letters, durations |
| Workers | Live workers, slot utilization, crashes, lost leases |
| Scheduling and dispatch | Firings, publishing results, queue depth, housekeeping |
| Infrastructure | PostgreSQL, RabbitMQ, Redis, heap, CPU, API traffic |

The [deployment guide](docs/deployment.md) covers scaling, networks, data volumes and troubleshooting. The [observability design](docs/architecture.md#observability-design) lists every metric.

The deployment runs on one machine, with single instances of the infrastructure and without TLS of its own. It is meant for development and demonstrations, [not for production](docs/deployment.md#limits).

**Public demonstration:** on 25 December 2026, the application was tested over HTTPS through a temporary [Cloudflare Quick Tunnel](docs/deployment.md#public-access-through-a-cloudflare-tunnel). A `DATA_PROCESSING` job submitted through the public address succeeded on its first attempt, and its result was verified independently. The tunnel URL is temporary, there is no permanent public demo, and the deployment is reachable only while its host machine is online.

## Documentation

| Document | Content |
|---|---|
| [Architecture](docs/architecture.md) | Components, technology choices, key decisions, security, metrics, known limitations |
| [Execution model](docs/execution-model.md) | Job states, transactions, race analysis, failure scenarios, retry rules |
| [Database](docs/database.md) | Schema, constraints, indexes and design notes |
| [API](docs/api.md) | Endpoints, rules, examples and error codes |
| [Deployment](docs/deployment.md) | Configuration, scaling, dashboards and troubleshooting |
| [Roadmap and status](docs/roadmap.md) | Phases, and the tests behind each requirement |

## License

Released under the [MIT License](LICENSE).
