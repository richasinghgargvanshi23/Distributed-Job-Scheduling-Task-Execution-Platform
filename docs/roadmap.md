# Roadmap and status

A phase is complete only when its exit criteria have been run and have passed.

| Phase | Scope | Exit criteria | Status |
|---|---|---|---|
| 1. Architecture | Requirements, design documents | Documents are consistent; schema and core SQL run on PostgreSQL | Complete |
| 2. Initialization | Maven modules, configuration, profiles | All modules build and both applications start | Complete |
| 3. Database | Migrations, entities, repositories | Migrations and constraints pass on PostgreSQL 18 | Complete |
| 4. Security | Registration, login, JWT, roles | Protected, forbidden and invalid-token cases pass | Complete |
| 5. Job APIs | Job lifecycle, validation, idempotency | API tests pass, including ownership and concurrent submission | Complete |
| 6. Scheduling | Schedule firing, due-job selection, priority | Delayed, cron and interval tests pass with two instances | Complete |
| 7. RabbitMQ | Topology, dispatcher, confirms, recovery of lost dispatches, dead-letter recording | Messaging tests pass on a real broker | Complete |
| 8. Workers | Worker process, claim, leases, fencing, execution, repeating failed jobs, heartbeat, graceful shutdown, worker list | Several processes share work and each job is claimed once | Complete |
| 9. Recovery | Timeout, reaper for crashed workers, detection of dead workers, dead-letter management | Kill, timeout and outage tests pass | Complete |
| 10. Coordination | Redis lock, concurrency keys, race tests | Race, fencing and duplicate-delivery tests pass | Complete |
| 11. Deployment | Metrics, dashboards, Docker Compose | The full stack runs locally with live dashboards | Complete |
| 12. Audit | Full test run, performance, security, documents | All tests pass and results are recorded | Complete |

The atomic claim, leases and fencing are built in Phase 8, because a worker is not safe without them. Phase 10 added the remaining coordination features: the housekeeping lock, and concurrency keys in the dispatcher and for workers that lose their database. Phase 11 added the platform-wide metrics, the `/stats` and `/queues` endpoints, the container images and the full Compose deployment with Prometheus and Grafana; `DeploymentIT` tests that deployment, including every dashboard panel.

The recovery of lost dispatches (the sweeper) moved from Phase 9 to Phase 7, because the dispatcher would lose jobs without it. For a similar reason the decision to repeat a failed job, with its backoff, moved to Phase 8: recording a failure has to say what happens next.

Phase 9 added one thing to the design: an administrator can dismiss a dead letter. Otherwise that of a malformed message, which has no job to requeue, could never be resolved.

Phase 12 audited the code, security, performance, deployment and documents. The full `clean verify` at the end of that phase, on 24 December 2026, executed 700 test cases without a failure, error or skipped test. That is a historical result: tests were added and source code changed afterwards.

The final full verification ran on 25 December 2026, on the final source code and with JDK 21.0.13:

```powershell
.\mvnw.cmd -B -ntp clean verify -DargLine=-Xmx512m
```

It ended with `BUILD SUCCESS` after 23 minutes and 7 seconds. The Surefire and Failsafe reports show:

| Level | Executed cases | Failures | Errors | Skipped |
|---|---|---|---|---|
| Unit | 246 | 0 | 0 | 0 |
| Integration | 530 | 0 | 0 | 0 |
| End to end | 37 | 0 | 0 | 0 |
| **Total** | **813** | **0** | **0** | **0** |

Both 700 and 813 count executed cases, not test methods: a parameterized method counts once for each set of inputs.

The audit of Phase 12 led to these corrections:

- The dispatcher's query no longer reads the whole jobs table when very many jobs wait. It passes the selected IDs to the update as an array instead of joining them, so PostgreSQL can look up just those jobs.
- `HTTP_REQUEST` jobs with an impossible port are rejected on submission.
- The OpenAPI document lists the real success codes and the error responses.
- Two tests no longer depend on the speed of the machine, and tests cover disabled `SIMULATED` jobs, results that the database rejects and unexpected failures of a handler.

## Requirement coverage

| Requirement | Design | Phase |
|---|---|---|
| Job management | [Jobs API](api.md#jobs) | 5 |
| Immediate, delayed, recurring, cron, priority | [Scheduling rules](execution-model.md#scheduling-rules) | 6 |
| Scheduling conflicts | Overlap and misfire policies, `version`, concurrency keys | 6, 10 |
| Queue management, acknowledgement, dead letters | [RabbitMQ topology](execution-model.md#rabbitmq-topology) | 7 |
| Independent workers, heartbeat, failure detection | [Worker behaviour](execution-model.md#worker-behaviour) | 8, 9 |
| Concurrent execution, timeout, history, shutdown | [Worker behaviour](execution-model.md#worker-behaviour) | 8, 9 |
| Retry, backoff, crash recovery | [Retry policy](execution-model.md#retry-policy), [Failure scenarios](execution-model.md#failure-scenarios) | 9 |
| Locking, idempotency, atomic claim | [Transactions](execution-model.md#transactions), [Race analysis](execution-model.md#race-analysis) | 5, 8, 10 |
| Authentication and roles | [Security design](architecture.md#security-design) | 4 |
| Metrics, health, logs, dashboards | [Observability design](architecture.md#observability-design) | 11 |

## Required test scenarios

Each scenario becomes at least one automated test.

| # | Scenario | Test level | Phase | Tests |
|---|---|---|---|---|
| 1 | Submit and execute multiple jobs | End to end | 8 | `JobExecutionIT` |
| 2 | Execution across independent workers | End to end | 8 | `JobExecutionIT` |
| 3 | Priority-based scheduling | Integration | 6, 7 | `DueJobSelectorIT`, `DispatcherIT` |
| 4 | Delayed execution | Integration | 6 | Selection when due: `DueJobSelectorIT` |
| 5 | Recurring jobs | Integration, end to end | 6 | `ScheduleFiringIT`, `ScheduleConcurrencyIT`, `SchedulingIT` |
| 6 | Concurrent job processing | Integration | 8 | `JobConsumerIT`, `JobExecutionIT` |
| 7 | Duplicate message delivery | Integration | 8, 10 | `JobConsumerIT`, `DeadLetterConsumerIT`, `ConcurrencyKeyIT` |
| 8 | Duplicate execution prevention | Concurrency, end to end | 8, 10 | `JobStoreIT`, `ConcurrencyKeyIT`, `ConcurrencyKeyDispatchIT`, `HousekeepingIT`, `CoordinationIT` |
| 9 | Worker crash | End to end, process killed | 9 | `WorkerFailureIT`, `WorkerFailureRecoveryIT` |
| 10 | Worker disconnection | End to end, network interrupted | 9 | `WorkerFailureIT` |
| 11 | Automatic retry | Integration, end to end | 8, 9 | `JobStoreIT`, `JobExecutionIT` |
| 12 | Exponential backoff | Unit and integration | 8 | `BackoffTest`, `JobStoreIT` |
| 13 | Dead-letter handling | Integration, end to end | 7, 9 | `DeadLetterConsumerIT`, `DeadLetterApiIT`, `WorkerFailureIT` |
| 14 | Execution timeout | Integration, end to end | 9 | `JobTimeoutIT`, `WorkerLifecycleIT`, `WorkerFailureIT` |
| 15 | PostgreSQL failure | Outage | 9 | API, scheduler, dispatcher, worker, recovery: `JobDatabaseFailureIT`, `ScheduleDatabaseFailureIT`, `DispatcherIT`, `WorkerOutageIT`, `JobExecutionIT`, `WorkerFailureRecoveryIT`, `WorkerFailureIT` |
| 16 | RabbitMQ failure | Outage | 7, 9 | `DispatcherIT`, `LostDispatchRecoveryIT`, `WorkerOutageIT`, `JobExecutionIT`, `WorkerFailureIT` |
| 17 | Recovery of unfinished jobs | End to end | 7, 9 | Undelivered jobs: `DispatchIT`; running jobs: `WorkerFailureIT` |

## Local environment considerations

| Concern | Approach |
|---|---|
| Project path contains spaces and `&` | Quote paths in all scripts. The Maven Wrapper, Surefire, Failsafe and the packaged JARs work from this path |
| Docker Compose derives its project name from the folder | Set `name: job-scheduler` explicitly |
| Limited memory | Memory limits for every container; tests share containers where isolation allows |
| Docker Engine 29 | Testcontainers 2.0.5 works with it |
| Windows can report a legacy time zone name such as `Asia/Calcutta`, which the PostgreSQL image rejects | Both applications run in UTC |
| PostgreSQL 18 images use a new data directory layout | The volume is mounted at `/var/lib/postgresql`; data survives recreating the container |
