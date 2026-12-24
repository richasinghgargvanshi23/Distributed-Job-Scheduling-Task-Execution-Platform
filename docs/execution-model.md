# Execution model

> This document describes the platform as it is implemented. [roadmap.md](roadmap.md) lists the tests that verify it.

It covers how a job moves from submission to completion, where each transaction begins and ends, and what happens when something fails between two steps.

## Job states

```mermaid
stateDiagram-v2
    [*] --> SCHEDULED
    SCHEDULED --> QUEUED: dispatch
    QUEUED --> RUNNING: claim
    QUEUED --> SCHEDULED: dispatch lost or key busy
    QUEUED --> DEAD: delivery limit reached
    RUNNING --> SUCCEEDED: success
    RUNNING --> RETRY_WAIT: failure, timeout or lost worker, attempts left
    RUNNING --> DEAD: the same, none left
    RETRY_WAIT --> QUEUED: dispatch
    SCHEDULED --> CANCELLED: cancel
    QUEUED --> CANCELLED: cancel
    RETRY_WAIT --> CANCELLED: cancel
    DEAD --> SCHEDULED: requeue
    SUCCEEDED --> [*]
    CANCELLED --> [*]
```

`SUCCEEDED`, `CANCELLED` and `DEAD` are terminal, although an administrator can requeue a `DEAD` job. A terminal job can also be [soft-deleted](database.md#deleting-jobs); deletion is a marker, not a state, so the final status is preserved.

## Identifiers that prevent stale actions

| Field | Changes when | Prevents |
|---|---|---|
| `dispatch_id` | Each dispatch | An old or duplicate message starting a job |
| `attempt` | Each claim; never decreases | An old worker overwriting a newer attempt |
| `attempt_limit` | Requeue and an interrupting shutdown raise it | Resetting `attempt`, which would break fencing |
| `lease_expires_at` | Claim and each renewal | A crashed worker holding a job forever |
| `deadline_at` | Each claim | A faulty worker renewing a lease forever |

## Transactions

Two rules apply to every write to `jobs`:

1. The write is a conditional `UPDATE` that names the expected state, or it follows a `SELECT ... FOR UPDATE` on that row.
2. No transaction stays open during a broker call, a Redis call or handler execution.

PostgreSQL runs at its default `READ COMMITTED` level. When two conditional updates target one row, the second waits for the first, then re-evaluates its condition against the committed row and matches nothing. Leases and due times use the database clock, so clock differences between hosts do not matter.

| Transaction | Contents |
|---|---|
| T1 Submit | Insert the job, or find the existing one for the idempotency key |
| T2 Fire schedule | Lock due schedules, insert jobs, advance `next_fire_at` |
| T3 Dispatch | Move due jobs to `QUEUED` with a new `dispatch_id` |
| T4 Confirm | Set `published_at` after the broker confirms |
| T5 Claim | Move the job to `RUNNING` and insert the execution row |
| T6 Finish | Record the outcome on the job and execution, and any dead letter |
| T7 Renew | Extend leases for the worker's running jobs |
| T8 Reap | Recover jobs with an expired lease or deadline |
| T9 Sweep | Return undelivered dispatches to `SCHEDULED` |

### T1: Submit

`INSERT ... ON CONFLICT DO NOTHING`, which covers both the idempotency key and, for T2, the schedule firing. If nothing was inserted, the existing job is read and its `request_hash` compared: a match returns that job and a mismatch returns 409. Catching a constraint violation instead would abort the transaction. Deleting a job releases its key. If the existing job is deleted between the insert and the read, the insert is tried again, up to three times in total.

### T2: Fire schedule

Every control-plane instance looks for due schedules once a second and fires each one in its own transaction, so a defective schedule cannot hold up the others.

```sql
-- name: lockDue
SELECT *
FROM job_schedules
WHERE id = :id
  AND enabled
  AND next_fire_at <= now()
FOR UPDATE SKIP LOCKED;
```

An instance that finds the row locked, already fired, paused or deleted gets nothing and moves on. The new job and the advanced `next_fire_at` commit together, so a crash either fires the schedule completely or leaves it due. `UNIQUE (schedule_id, scheduled_for)` is a second safeguard: it prevents a duplicate even without the lock. The overlap check is safe because the schedule row is locked.

`next_fire_at` is always moved past the current time, so one pass creates at most one job per schedule however many firings were missed. A restart needs no recovery step, because the schedule is simply still due.

User changes take the same lock and wait for a firing in progress. A firing does not change `version`, so it cannot make a user's edit fail.

### T3: Dispatch

```sql
-- name: dispatch
WITH due AS MATERIALIZED (
    SELECT id
    FROM jobs
    WHERE status IN ('SCHEDULED', 'RETRY_WAIT')
      AND next_run_at <= now()
      -- and, for a job with a concurrency key: the key is free and no due job is ahead of it
    ORDER BY priority DESC, next_run_at, id
    LIMIT :batchSize
    FOR UPDATE SKIP LOCKED
)
UPDATE jobs j
SET status = 'QUEUED',
    dispatch_id = gen_random_uuid(),
    queued_at = now(),
    published_at = NULL,
    updated_at = now()
WHERE j.id = ANY (ARRAY(SELECT id FROM due))
RETURNING j.id, j.dispatch_id, j.priority, j.correlation_id, j.next_run_at;
```

`SKIP LOCKED` lets several control-plane instances dispatch at once without selecting the same rows. The CTE is materialized so that the limited, locking subquery is evaluated once. Its IDs are passed as an array rather than joined: PostgreSQL cannot estimate the computed limit, and with very many waiting jobs it would read the whole table for the join. `RETURNING` has no defined order, so the result is sorted again by the same three columns.

The order is always the same for the same jobs: higher priority first, then the longest overdue, then the lower ID, which is the job created first.

The number of `QUEUED` jobs is capped. Without a cap, a large backlog would move into the broker, where priorities can no longer be edited. When the cap is reached, the highest-priority due job takes the next free place. Several dispatchers can exceed the cap by at most one batch each.

The dispatcher runs once a second in every control-plane instance and continues without a pause while full batches succeed. It first checks that RabbitMQ is reachable. During an outage jobs therefore stay `SCHEDULED`, where users can still edit them.

### T4: Confirm

Publishing happens after T3 commits. A batch of up to 100 messages is sent in priority order on one channel, and the confirms are awaited together for at most 5 seconds. On a positive confirm, `published_at` is set where `dispatch_id` still matches and the job is still `QUEUED`. A fast worker may already have claimed the job; the update then matches nothing, which is harmless.

| Broker's answer | Meaning | `published_at` |
|---|---|---|
| Confirm | The queue has stored the message | Set |
| Return, then confirm | No queue is bound; the message is gone | Stays empty |
| Negative confirm, or the channel closed first | The queue is full, the exchange is missing or the connection was lost | Stays empty |
| Nothing within 5 seconds | Unknown; it may have arrived | Stays empty |

Whatever stays empty is handled by T9. After any failure the dispatcher also declares the exchanges and queues again, in case someone deleted them.

### T5: Claim

```sql
-- name: claim
UPDATE jobs
SET status = 'RUNNING',
    worker_id = :workerId,
    attempt = attempt + 1,
    started_at = now(),
    lease_expires_at = now() + make_interval(secs => :leaseSeconds),
    deadline_at = now() + make_interval(secs => timeout_seconds + :graceSeconds),
    updated_at = now()
WHERE id = :jobId
  AND status = 'QUEUED'
  AND dispatch_id = :dispatchId
RETURNING attempt; -- and what the worker needs to run the job
```

The lease lasts 60 seconds. The deadline is the job's timeout plus 60 seconds. One row means this worker owns the attempt. No row means the message is stale, duplicated or for a cancelled job, so it is acknowledged and dropped. The execution row is inserted in the same transaction.

If the job has a `concurrency_key` that is already running, the partial unique index rejects the claim. The transaction rolls back, and a second one returns the job to `SCHEDULED` for 5 seconds. No attempt is used. This is rare, because T3 does not dispatch such jobs.

If the connection breaks while a claim commits, the worker does not know that it owns the job. The returned message is then out of date, and T8 recovers the job when its lease runs out.

### T6: Finish

```sql
-- name: complete
UPDATE jobs
SET status = 'SUCCEEDED',
    result = CAST(:result AS jsonb),
    last_error = NULL,
    finished_at = now(),
    worker_id = NULL,
    lease_expires_at = NULL,
    deadline_at = NULL,
    updated_at = now()
WHERE id = :jobId
  AND status = 'RUNNING'
  AND worker_id = :workerId
  AND attempt = :attempt;
```

Failures use the same condition and move the job to `RETRY_WAIT` or `DEAD`, see [Retry policy](#retry-policy). A `DEAD` transition inserts its `dead_letters` row in the same transaction, so the two always agree. No matching row means the attempt was already recovered, and the late result is discarded.

If PostgreSQL is unavailable, the worker repeats T6 every 5 seconds. The slot stays occupied meanwhile, so the worker takes no new work. If the worker shuts down before the database returns, the job is left to its lease.

If the connection drops during commit, the worker cannot tell whether T6 succeeded. It retries, finds no matching row, and reads the execution row to learn the recorded outcome.

The message is acknowledged only after T6 commits.

### T7: Renew

Every 15 seconds a worker extends its 60-second leases in one statement, matching `worker_id`, `attempt` and `RUNNING`. Jobs that are not returned have been taken away, so the worker interrupts them and T6 discards whatever they still report. Renewal continues while the worker shuts down. The heartbeat is written right after it.

If PostgreSQL is unreachable, the worker keeps executing. In a full outage the reaper cannot run either. If only this worker is cut off, another worker may run the job concurrently; fencing then allows only the newer attempt to record a result.

A job with a concurrency key is the exception. Once its lease runs out, another job with that key may start elsewhere. The worker therefore interrupts it if the lease could not be renewed for 45 of its 60 seconds, measured from just before the last successful renewal. The attempt is recorded as `INTERRUPTED` and costs nothing if the database returns before T8 takes the job, and becomes `LOST` otherwise.

### T8: Reap

```sql
-- name: reapable
SELECT id
FROM jobs
WHERE status = 'RUNNING'
  AND (lease_expires_at < now() OR deadline_at < now())
ORDER BY lease_expires_at
LIMIT 1000;
```

This read runs every 10 seconds in every control-plane instance, so that each one notices a database failure. One instance then recovers each job found in a transaction of its own:

1. Lock the row with `FOR UPDATE SKIP LOCKED`, repeating the condition. Nothing is found if another instance is recovering the job, or if its worker has renewed the lease or finished meanwhile.
2. Move the job to `RETRY_WAIT` with the usual backoff, or to `DEAD` if no attempt is left.
3. Close the execution, and for a `DEAD` job insert the dead letter.

| Expired | Attempt becomes | Meaning |
|---|---|---|
| Lease | `LOST` | The worker crashed or cannot reach PostgreSQL |
| Only the deadline | `TIMED_OUT` | The worker is alive, but its handler ignores the timeout |

Either way the attempt counts, so a job that kills its worker cannot loop forever. One job that cannot be recovered does not hold up the others.

The same pass marks workers as `DEAD` whose last heartbeat is over 60 seconds old. This affects no job: only the lease and the deadline decide about those.

For 60 seconds after startup or a database error, nothing is taken from workers. This gives healthy ones time to renew leases that expired during the outage. `grace-after-outage` sets this time and should be at least the workers' `lease-duration`.

### T9: Sweep

Runs every 10 seconds, with `FOR UPDATE SKIP LOCKED`.

| Condition on a `QUEUED` job | Meaning |
|---|---|
| Not confirmed within 30 seconds | The publish failed or the dispatcher crashed |
| Confirmed over 10 minutes ago and the queue is empty | The broker lost the message |
| Confirmed over 60 minutes ago | Safety net, regardless of queue depth |

The job returns to `SCHEDULED` and receives a new `dispatch_id` at its next dispatch. Its attempts are unchanged. If the queue cannot be inspected, it does not count as empty. If the original message does arrive later, its `dispatch_id` no longer matches and it is dropped.

### Housekeeping

T8 and T9 are housekeeping: once is enough, whichever instance does it. Each pass goes as follows:

1. Take the task's lock in Redis with `SET NX PX`, valid for 30 seconds. If another instance holds it, skip this pass.
2. Increase the task's number in `housekeeping_turns`. This is now the pass's turn.
3. Make each change in a transaction that first reads the row with that turn `FOR SHARE`. If the number has moved on, nothing is changed and the pass ends.
4. Between changes, renew the lock once a third of its time has passed. If it is gone, the pass ends.
5. Release the lock, but only if it is still this pass's own.

| Situation | What happens |
|---|---|
| The instance crashes | The lock expires after at most 30 seconds |
| The instance is paused until its lock has expired | Its next change finds a later turn, or its renewal finds the lock gone; it changes nothing more |
| A change is in progress while another instance begins | Step 2 of the other waits for the change to commit |
| Redis is down or does not answer | Every instance does the work without the lock. The latest pass wins, and the row locks and repeated conditions of T8 and T9 hold as always |
| Redis restarts and forgets the lock | The renewal fails and the pass ends; the next one continues |
| PostgreSQL is down | Nothing can be changed |

A pass that ends early loses nothing: whatever it did not reach is still found by the next one. Firing schedules (T2) and dispatching (T3) take no lock, because several instances can share that work.

## Concurrency keys

An owner's jobs with the same `concurrency_key` never run at the same time. Three measures work together:

| Where | Measure | Purpose |
|---|---|---|
| T5 | The partial unique index `uq_jobs_running_concurrency_key` admits one `RUNNING` job per owner and key | The guarantee |
| T3 | A job is dispatched only if no job with its key is `QUEUED` or `RUNNING`, and no due job with its key is ahead of it | Order by priority; waiting jobs take no place in the queue |
| Worker | A job with a key is interrupted before a lease that cannot be renewed runs out | The previous holder has stopped when T8 releases the key |

The key is held exactly while a job is `RUNNING`. Every way out of that state releases it:

| Event | Effect on the key |
|---|---|
| Success, failure, timeout, shutdown | Released when T6 commits |
| Waiting for the next attempt | Not held; another job may run first |
| Cancelling a `QUEUED` job | The next job can be dispatched |
| Worker crashes | Held until the lease runs out and T8 recovers the job |
| Late report of a job that was taken away | None; T6 matches nothing |

Two dispatchers can still queue two jobs with one key if a more urgent one is submitted at just that moment. The index then rejects the second claim. Selecting jobs takes time in proportion to those waiting for a key: with 20,000 on a single one it took 0.3 to 0.4 seconds.

An interrupt can only ask a handler to stop. One that ignores it, or an external system that is still processing its request, can overlap with the next job.

## Race analysis

| Race | Outcome |
|---|---|
| Two workers receive the same message | Both attempt T5; the row lock serializes them and one matches |
| Two reapers find the same job | Each locks the row and repeats the condition; one recovers the job, the other finds nothing |
| Two dispatchers poll together | `SKIP LOCKED` gives them different rows |
| Confirm against claim or cancel | The confirm matches only a `QUEUED` job with its `dispatch_id`, otherwise nothing |
| Confirm against sweep | If the sweep wins, the confirm matches nothing and the job is dispatched again |
| Two administrators requeue one dead letter | The job row is locked first; the second finds the dead letter resolved and gets 409 |
| Delete against requeue | Both lock the job row first; if delete wins, requeue returns 409, and if requeue wins, delete returns 409 |
| Cancel against claim | Whichever commits first wins; the other matches nothing and cancel returns 409 |
| Edit against dispatch | The edit locks the row; dispatch skips it until the next poll |
| Timeout against the end of the handler | A lock in the worker decides: a handler that has returned is no longer interrupted, and one that was interrupted has timed out |
| Finish against reap | One commits first; the other finds the job is no longer in that attempt |
| Renew against reap | The reaper skips locked rows; a renewal that waited finds the job gone |
| Sweep against claim | The row lock serializes them; the loser matches nothing |
| Two schedulers fire one schedule | One gets the row lock, the other skips it; the unique constraint is a second safeguard |
| Edit, pause or delete against firing | The change waits for the firing to commit, then applies to the new state |
| Two jobs with one concurrency key | The partial unique index admits one |
| Two instances do housekeeping | The Redis lock admits one; if it fails, only the latest turn can change anything |
| Stale housekeeper against the next one | The turn row serializes them: either the old change commits before the new pass begins, or it does not happen |

**Deadlock avoidance:** transactions lock tables in the order `housekeeping_turns`, `job_schedules`, `jobs`, `job_executions`, `dead_letters`. Batch operations that could meet other batches use `SKIP LOCKED` and never wait.

## No job can remain stuck

Every non-terminal state has an exit that does not depend on the process that put the job there.

| State | Normal exit | Fallback |
|---|---|---|
| `SCHEDULED`, `RETRY_WAIT` | Any dispatcher | Any other control-plane instance |
| `QUEUED` | Claim | Broker redelivery, then T9 |
| `RUNNING` | T6 | T8 on lease expiry, or on deadline if the lease is still renewed |

This requires at least one running control-plane instance and an available PostgreSQL.

## RabbitMQ topology

```mermaid
flowchart LR
    D[Dispatcher] --> E{{"jobs.exchange (direct)"}}
    E --> Q[["jobs.queue (quorum)"]]
    Q --> W[Workers]
    Q -->|rejected or over delivery limit| X{{"jobs.dlx (direct)"}}
    X --> DQ[["jobs.dlq (quorum)"]]
    DQ --> C[Dead-letter consumer]
    C --> T[(dead_letters)]
```

| Setting | Value | Reason |
|---|---|---|
| Queue type | `quorum`, durable | Strict priority, delivery limit, at-least-once dead-lettering |
| Message priority | Job priority, 0 to 9 | Quorum queues support 0 to 31 without extra declaration |
| `x-delivery-limit` | 20 | Stops a message that repeatedly crashes consumers |
| `x-dead-letter-strategy` | `at-least-once` | A dead letter is not lost in transit |
| `x-overflow` | `reject-publish` | Required by at-least-once dead-lettering |
| `x-max-length` | 10,000; the dispatch cap is 1,000 | Bounds broker memory and disk |
| `x-consumer-timeout` | 30 minutes, set explicitly | Must exceed the maximum job timeout of 15 minutes plus grace |
| `x-delivery-limit` of `jobs.dlq` | -1 (none) | Messages over the default limit of 20 would be dropped, because this queue has no dead-letter exchange |
| Routing keys | `jobs.ready`, `jobs.dead` | |
| Publisher | Persistent, mandatory, confirms | Detects unroutable and unconfirmed messages |
| Consumer | Manual ack, one consumer per slot with prefetch 1 | A worker holds only what it can run, which preserves priority. `WORKER_PREFETCH_PER_SLOT` raises it |

A message contains only `jobId`, `dispatchId` and `correlationId`. Payloads stay in PostgreSQL.

| Consumer situation | Response |
|---|---|
| Outcome recorded, or message stale | Ack |
| Job became `DEAD` | Reject without requeue; it goes to the dead-letter queue |
| Malformed message | Reject without requeue |
| PostgreSQL unavailable before the claim | Pause 5 seconds, then nack with requeue; this does not count toward the delivery limit |
| Worker is shutting down | Nack with requeue at once |
| Connection to the broker lost during execution | The job continues and its outcome is recorded. The broker delivers the message again, and it is dropped as outdated |

The application that connects first declares this topology, and it is declared again after every reconnect.

The dead-letter consumer runs in the control plane and acknowledges a message only after its transaction commits.

| Dead letter | Action |
|---|---|
| Job is still `QUEUED` under that `dispatch_id` | No worker claimed it: move the job to `DEAD` and insert the `dead_letters` row in one transaction |
| Job has any other state or `dispatch_id` | Nothing to record. T6 or T8 already did, or the message is a duplicate, outdated, or for a cancelled or deleted job |
| Not a valid job message | Insert it with its content, shortened to 10,000 characters. The row ID is derived from the content, so identical messages are stored once |
| PostgreSQL fails | Pause 5 seconds and return the message to the queue, however often that takes |

`ON CONFLICT DO NOTHING` on `(job_id, dispatch_id)` is a second safeguard against duplicates.

## Worker behaviour

- **Slots:** `WORKER_CAPACITY` threads, 4 by default, each with its own consumer. A thread claims, runs and records one job, then acknowledges its message.
- **Identity:** each process registers under a new UUID at startup, with its hostname and capacity. A restarted worker is a new worker, so it cannot be confused with its predecessor.
- **States:** `ACTIVE`, `DRAINING`, `STOPPED` and `DEAD`. The control plane marks a worker `DEAD` after 60 seconds without a heartbeat, see [T8](#t8-reap). A worker marked `DEAD` that heartbeats again becomes `ACTIVE`.
- **Heartbeats:** written to PostgreSQL every 15 seconds. A worker's current load is the number of `RUNNING` jobs that name it.
- **Timeout:** applies to every job type. The handler thread is interrupted, the attempt is recorded as `TIMED_OUT`, and retry rules apply. A result that arrives after the timeout does not count. A running SQL query does not react to an interrupt, so `REPORT_GENERATION` also limits its query, to one second more than the timeout.
- **Stuck handler:** if the thread ignores interruption, its slot stays occupied and the acknowledgement is held, so the broker sends no more work to that slot. The worker reports itself unhealthy when every slot is stuck. If the handler does not return within 60 seconds of the timeout, T8 gives the job to another worker.
- **Graceful shutdown:** stop consuming, mark the worker `DRAINING` and wait up to 30 seconds for running jobs. Then interrupt what remains and return it for immediate retry. A handler that ignores the interrupt for 5 more seconds is left behind, and its lease runs out.
- **Interrupts** reach only the handler. Recording the outcome cannot be interrupted by accident.

## Retry policy

`delay = min(maxDelay, initialDelay × multiplier^(attempt - 1))`, with random jitter of up to 20 percent either way so that jobs which failed together do not retry together.

| Failure | Retried |
|---|---|
| Handler exception, timeout, lost worker | Yes, until `attempt_limit` |
| Invalid payload, HTTP 4xx other than 408 and 429 | No, straight to `DEAD` |
| HTTP 3xx, internal address, host not allowed, unknown job type | No, straight to `DEAD` |
| Shutdown interrupted the job | Yes, without delay; `attempt_limit` rises by one, so it costs no attempt |

## Scheduling rules

- **Cron:** Spring six-field expressions evaluated in the schedule's own time zone, including daylight-saving changes. A time inside the hour skipped in spring does not fire that day, and one inside the hour repeated in autumn fires twice. Schedules that must run exactly once a day should use `UTC` or a time outside those hours. Expressions that fire more often than every 10 seconds are rejected.
- **Interval:** fixed period of at least 10 seconds, measured from the planned time so that it does not drift. The first firing is one period after creation or resumption.
- **Overlap:** `ALLOW` creates a job regardless; `SKIP` does not fire while an earlier job from the schedule is unfinished. That firing is dropped, not postponed.
- **Misfire after downtime:** `FIRE_ONCE` runs once for all missed times, as the job planned for the first of them; `SKIP` drops a firing that is more than 30 seconds late and waits for the next one.
- **Precision:** a schedule fires up to about a second after its planned time. The job keeps the planned time as `scheduledFor`.

## Failure scenarios

| Failure | Detection | Recovery |
|---|---|---|
| Worker crashes before claiming | Connection closes | Broker redelivers |
| Worker crashes while running | Lease expires | T8 reschedules |
| Worker crashes after T6, before ack | Connection closes | Redelivered message matches nothing and is dropped |
| Worker loses its network | Lease expires | T8 reschedules; fencing rejects the late result |
| Handler exceeds its timeout | Timer in the worker | Interrupted, then retried |
| Handler ignores its timeout | Deadline passes | T8 reschedules; the slot stays occupied until the handler returns |
| Control plane crashes during recovery | Transaction rolls back | Another instance, or the same one after its restart |
| Dispatcher crashes after T3 | `published_at` is empty | T9 |
| RabbitMQ is down | Connection fails | Dispatch pauses; T9 returns affected jobs |
| RabbitMQ stops answering | No confirm within 5 seconds, then missed heartbeats | T9; the connection is replaced |
| Queue or exchange was deleted | Message returned, or channel closed | Declared again; T9 returns affected jobs |
| Queue is full | Negative confirm | T9 returns affected jobs, which are tried again |
| Confirm cannot be recorded | `published_at` is empty | T9 dispatches again; only the newer message can be claimed |
| Dead letter cannot be recorded | Transaction fails | The message returns to the dead-letter queue |
| RabbitMQ loses its data | Old `QUEUED` jobs with an empty queue | T9 |
| PostgreSQL is down | Connection errors | Workers stop claiming and retry T6; the API returns 503 |
| Redis is down | Connection errors | Housekeeping runs without the lock and stays safe through its turn numbers |
| Control plane stops during housekeeping | Lock expires | Another instance continues after at most 30 seconds |
| Control plane is down | Health check | Running jobs finish; due jobs and schedules wait for a restart |

## Delivery guarantee

Execution is **at least once**. At most one worker owns an attempt, and at most one outcome is recorded for it.

Exactly-once side effects are not possible in general: a worker can call an external system and crash before recording that it did so. Handlers therefore receive a stable key derived from the job ID. `HTTP_REQUEST` sends it as an `Idempotency-Key` header, so a receiver that supports it can discard repeats.
