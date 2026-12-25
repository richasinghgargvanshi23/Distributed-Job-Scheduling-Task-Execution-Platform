# API design

> This document describes the platform as it is implemented. [roadmap.md](roadmap.md) lists the tests that verify it.

All paths start with `/api/v1` and use JSON. Times are ISO 8601 in UTC. The generated OpenAPI document (`dev` profile) describes every endpoint with its success and error responses.

## Conventions

- **Authentication:** `Authorization: Bearer <token>` on every endpoint except registration, login and health checks.
- **Ownership:** users see only their own resources, and another user's resource returns 404. Administrators can read every job and schedule, but only the owner can change one.
- **Pagination:** `page` (from 0) and `size` (default 20, maximum 100). Responses contain `items`, `page`, `size` and `totalItems`.
- **Correlation:** an optional `X-Correlation-Id` header is returned in the response and carried through to worker logs.
- **Errors:** `application/problem+json` as defined by RFC 9457.

```json
{
  "title": "Conflict",
  "status": 409,
  "detail": "A job that is RUNNING cannot be cancelled",
  "code": "INVALID_JOB_STATE",
  "correlationId": "5f0c6c1e"
}
```

| Status | Used when |
|---|---|
| 400 | Validation failed; `errors` lists each field |
| 401 / 403 | Token missing or invalid / role not sufficient |
| 404 | Resource does not exist or belongs to someone else |
| 409 | State conflict, stale `version`, or idempotency key reused with different content |
| 413 | Payload over 64 KB, or request over 256 KB |
| 429 | Too many login attempts or registrations |
| 503 | PostgreSQL is unavailable or, for `/queues`, RabbitMQ |

## Authentication

| Method | Path | Description |
|---|---|---|
| POST | `/auth/register` | Create a `USER` account; returns 201, or 403 if registration is disabled |
| POST | `/auth/login` | Return an access token and its expiry |
| GET | `/auth/me` | Current user |

```http
POST /api/v1/auth/register
{ "username": "asha", "email": "asha@example.com", "password": "a long passphrase" }

POST /api/v1/auth/login
{ "username": "asha", "password": "a long passphrase" }
```
```json
{ "accessToken": "eyJhbGci...", "tokenType": "Bearer", "expiresAt": "2026-12-23T18:30:00Z" }
```

- **Username:** 3 to 50 letters, digits, dots, underscores or hyphens. Case does not matter when logging in.
- **Password:** at least 12 characters and at most 72 bytes, which is the most that BCrypt reads.
- **Role:** always `USER`; a role in the request is ignored.
- **Disabling registration:** registration is enabled by default. With `REGISTRATION_ENABLED=false`, every valid registration request gets 403 `REGISTRATION_DISABLED`, whether or not the name is taken. Existing accounts can still log in and keep working.
- **Limits:** 5 failed logins in a row for one username from one address, and 100 logins from one address, per 15 minutes; 20 registrations from one address per hour. A 429 response includes `Retry-After`.
- **Disabled accounts:** they cannot log in, and `/auth/me` rejects them. Every other endpoint accepts a token that was already issued until it expires, 30 minutes after login by default.

| Code | Status | Meaning |
|---|---|---|
| `VALIDATION_FAILED` | 400 | See `errors`; rejected values are not repeated |
| `INVALID_CREDENTIALS` | 401 | Unknown user, wrong password or disabled account; deliberately not distinguished |
| `AUTHENTICATION_REQUIRED` | 401 | No token was sent |
| `INVALID_TOKEN` | 401 | The token is malformed, altered or expired. `/auth/me` also returns this if the account is disabled |
| `ACCESS_DENIED` | 403 | The role does not allow this |
| `REGISTRATION_DISABLED` | 403 | New accounts cannot be created |
| `ACCOUNT_EXISTS` | 409 | The username or email address is taken; which one is not stated |
| `RATE_LIMITED` | 429 | Too many attempts |

## Jobs

| Method | Path | Description | Success | Allowed states |
|---|---|---|---|---|
| POST | `/jobs` | Submit a job | 201, or 200 for a repeat | |
| GET | `/jobs` | List jobs, newest first | 200 | |
| GET | `/jobs/{id}` | Status, settings and result | 200 | |
| PATCH | `/jobs/{id}` | Change name, payload, priority, run time, timeout or retry policy | 200 | `SCHEDULED`, `RETRY_WAIT` |
| POST | `/jobs/{id}/cancel` | Cancel before execution | 200 | `SCHEDULED`, `QUEUED`, `RETRY_WAIT` |
| DELETE | `/jobs/{id}` | Hide the job and keep its history (soft delete) | 204 | `SUCCEEDED`, `DEAD`, `CANCELLED` |
| GET | `/jobs/{id}/executions` | Every attempt, first to last | 200 | |

### Who can do what

| Caller | Read | Change, cancel, delete |
|---|---|---|
| Owner | Yes | Yes, in the allowed states |
| Another `USER` | 404 | 404 |
| `ADMIN` who is not the owner | Yes | 403 |

The owner always comes from the access token. An `ownerId` in a request is ignored, as is any other unknown top-level field. The 404 for another user's job is the same as for a job that does not exist.

### Submitting a job

```http
POST /api/v1/jobs
Idempotency-Key: report-2026-12
```
```json
{
  "name": "Monthly job report",
  "type": "REPORT_GENERATION",
  "payload": { "from": "2026-12-01T00:00:00Z", "to": "2027-01-01T00:00:00Z" },
  "priority": 7,
  "runAt": "2027-01-01T02:00:00Z",
  "timeoutSeconds": 120,
  "retry": { "maxAttempts": 5, "initialDelayMs": 2000, "multiplier": 2.0, "maxDelayMs": 60000 },
  "concurrencyKey": "reports"
}
```

| Field | Rules | Default |
|---|---|---|
| `name` | Required, up to 150 characters | |
| `type`, `payload` | Required; see [Job types](#job-types) | |
| `priority` | 0 (lowest) to 9 (highest) | 5 |
| `runAt` | A time within 365 days of now; a past time means as soon as possible | Now |
| `delaySeconds` | 0 to 31536000; not together with `runAt` | |
| `timeoutSeconds` | 1 to 900 | 300 |
| `retry.maxAttempts` | 1 to 20 | 3 |
| `retry.initialDelayMs` | 0 to 86400000 | 1000 |
| `retry.multiplier` | 1 to 10, at most 2 decimals | 2 |
| `retry.maxDelayMs` | `initialDelayMs` to 86400000 | 300000, or `initialDelayMs` if that is larger |
| `concurrencyKey` | Up to 200 characters | None |

Your jobs with the same `concurrencyKey` run one at a time, on whichever worker is free. Those that wait stay `SCHEDULED` or `RETRY_WAIT` and can still be edited or cancelled; the one with the highest priority goes next. A job that waits for its next attempt does not hold the key, so another job can run in between. Keys of other users are separate. See [Concurrency keys](execution-model.md#concurrency-keys).

A new job returns 201 with its path in the `Location` header:

```json
{
  "id": "01a2a39f-7e8a-7513-999c-e62ae034bb0f",
  "ownerId": "01a2a39f-7af6-7a9c-93a1-5d0c5f7be210",
  "scheduleId": null,
  "scheduledFor": null,
  "name": "Monthly job report",
  "type": "REPORT_GENERATION",
  "payload": { "from": "2026-12-01T00:00:00Z", "to": "2027-01-01T00:00:00Z" },
  "priority": 7,
  "status": "SCHEDULED",
  "nextRunAt": "2027-01-01T02:00:00Z",
  "timeoutSeconds": 120,
  "retry": { "maxAttempts": 5, "initialDelayMs": 2000, "multiplier": 2.00, "maxDelayMs": 60000 },
  "attempt": 0,
  "attemptLimit": 5,
  "idempotencyKey": "report-2026-12",
  "concurrencyKey": "reports",
  "correlationId": "5f0c6c1e",
  "workerId": null,
  "result": null,
  "lastError": null,
  "createdAt": "2026-12-23T16:20:00Z",
  "updatedAt": "2026-12-23T16:20:00Z",
  "startedAt": null,
  "finishedAt": null,
  "version": 0
}
```

### Idempotency

`Idempotency-Key` is optional: 1 to 200 visible ASCII characters, unique per owner.

- Repeating a key with the same request returns the original job with 200, even when the requests arrive at the same moment. Field order and explicitly stated default values make no difference.
- Reusing a key for a different request returns 409 `IDEMPOTENCY_KEY_REUSED`.
- Without a key, every request creates a job.
- After a 503 or a lost response, repeat the request with the same key.

### Listing jobs

`GET /jobs?status=SCHEDULED&type=DATA_PROCESSING&page=0&size=20`

Filters are `status`, `type` and `scheduleId`, and they combine. `page` can be at most 10000. An administrator's list covers all owners.

```json
{
  "items": [
    {
      "id": "01a2a39f-7e8a-7513-999c-e62ae034bb0f",
      "ownerId": "01a2a39f-7af6-7a9c-93a1-5d0c5f7be210",
      "scheduleId": null,
      "name": "Monthly job report",
      "type": "REPORT_GENERATION",
      "priority": 7,
      "status": "SCHEDULED",
      "attempt": 0,
      "nextRunAt": "2027-01-01T02:00:00Z",
      "createdAt": "2026-12-23T16:20:00Z",
      "finishedAt": null,
      "version": 0
    }
  ],
  "page": 0,
  "size": 20,
  "totalItems": 1
}
```

Payloads and results can be large, so only `GET /jobs/{id}` returns them.

### Updating a job

Only a job that waits in the database can be changed. Once it is `QUEUED`, usually within a second of being due, it can only be cancelled, and once it is `RUNNING` neither is possible.

```http
PATCH /api/v1/jobs/{id}
```
```json
{ "version": 0, "priority": 9, "retry": { "maxAttempts": 8 } }
```

- `version` is required and must equal the version last read. Otherwise the job was changed in between, and the response is 409 `VERSION_CONFLICT`: read the job again before retrying.
- Fields that are absent or null stay unchanged. The rules are the same as for submission.
- The type and both keys cannot be changed.
- `maxAttempts` must exceed the attempts already made.

### Execution history

```json
{
  "items": [
    {
      "id": "01a2a3a1-02b4-7c55-8f0e-3f1f0c1d2e3f",
      "attempt": 1,
      "workerId": "01a2a390-6c1d-7a10-b1c2-9d8e7f6a5b4c",
      "status": "FAILED",
      "startedAt": "2027-01-01T02:00:01Z",
      "finishedAt": "2027-01-01T02:00:03Z",
      "durationMs": 2000,
      "result": null,
      "error": "Connection reset"
    }
  ]
}
```

| Status | Meaning |
|---|---|
| `RUNNING` | In progress; there is no `finishedAt` |
| `SUCCEEDED` | `result` is set and copied to the job |
| `FAILED` | `error` says why |
| `INTERRUPTED` | The worker shut down; the job is repeated without losing an attempt |
| `TIMED_OUT` | The attempt took longer than `timeoutSeconds`; repeated like a failure |
| `LOST` | The worker crashed or lost its connection; repeated like a failure. `durationMs` is null, because it is unknown |

### Deleting a job

- Success returns 204. A job in any other state returns 409.
- The job then returns 404 to its owner on every endpoint, including a second `DELETE`, and no longer appears in lists.
- Executions and dead letters are preserved. Open dead letters are resolved as `JOB_DELETED`.
- Administrators can read deleted jobs and their executions by adding `includeDeleted=true` to `GET /jobs`, `GET /jobs/{id}` or `GET /jobs/{id}/executions`. Deleted jobs carry `deletedAt` and `deletedBy`. For other users the parameter returns 403.
- Deletion cannot be undone through the API, and it releases the job's idempotency key.

See [Deleting jobs](database.md#deleting-jobs) for what is stored.

### Job error codes

| Code | Status | Meaning |
|---|---|---|
| `VALIDATION_FAILED` | 400 | See `errors` |
| `BAD_REQUEST` | 400 | The body is not JSON, or a path or query parameter has the wrong type |
| `ACCESS_DENIED` | 403 | An administrator tried to change someone else's job, or a user asked for deleted jobs |
| `NOT_FOUND` | 404 | No such job is visible to the caller |
| `INVALID_JOB_STATE` | 409 | The job's status does not allow this |
| `VERSION_CONFLICT` | 409 | The job changed after it was read |
| `IDEMPOTENCY_KEY_REUSED` | 409 | The key belongs to a different request |
| `CONCURRENT_CHANGE` | 409 | The job with this key kept changing; repeat the request |
| `PAYLOAD_TOO_LARGE` | 413 | The payload exceeds 64 KB, or the request exceeds 256 KB or 50 levels of nesting |
| `SERVICE_UNAVAILABLE` | 503 | PostgreSQL cannot be reached |

```json
{
  "title": "Bad Request",
  "status": 400,
  "detail": "The request is invalid",
  "code": "VALIDATION_FAILED",
  "errors": [
    { "field": "name", "message": "must not be blank" },
    { "field": "priority", "message": "must be less than or equal to 9" }
  ],
  "correlationId": "5f0c6c1e"
}
```

General rules are checked before the payload, so payload problems may appear only once the other fields are valid.

### Job types

| Type | Payload |
|---|---|
| `HTTP_REQUEST` | `method` (`GET`, `HEAD`, `POST`, `PUT`, `PATCH`, `DELETE`), `url`, optional `headers` and `body`; public addresses and ports from 1 to 65535 only |
| `REPORT_GENERATION` | `from`, `to`, at most 366 days apart; summarizes the owner's jobs as CSV |
| `DATA_PROCESSING` | `records` (1 to 1000000), `seed`; CPU-bound generation, aggregation and checksum |
| `SIMULATED` | `durationMs` (0 to 900000), optional `failUntilAttempt` (1 to 100) and `ignoreInterrupt`; for demonstrations and tests |

- Payloads are validated on submission and again before execution. Unlike the rest of the request, a payload must not contain unknown fields.
- Every type is ended after `timeoutSeconds`, and a result that comes later does not count. `REPORT_GENERATION` is a single query, which fails after 15 seconds at the latest.
- `HTTP_REQUEST` succeeds with a 2xx answer. 5xx, 408, 429 and connection errors are repeated; every other status, including redirects, ends the job. The request carries the job's ID as `Idempotency-Key`.
- `SIMULATED` is accepted only if `SIMULATED_JOBS_ENABLED` is true, which is the default in the `dev` profile only.
- Payloads are stored unencrypted and administrators can read them. Do not put long-lived secrets in `headers` or `body`.

| Type | Result |
|---|---|
| `HTTP_REQUEST` | `status`, `contentType`, `body` as text (up to 32 KB) and `truncated` |
| `REPORT_GENERATION` | `format`, `rows` and `content`: one line for each type and status, with the number of jobs and attempts |
| `DATA_PROCESSING` | `records`, `total`, `categories` and `sha256`; the same for the same input |
| `SIMULATED` | `attempt`, `durationMs` |

## Schedules

A schedule creates jobs repeatedly. For a job that runs once at a given time, submit it with `runAt` or `delaySeconds` instead.

| Method | Path | Description | Success |
|---|---|---|---|
| POST | `/schedules` | Create | 201 |
| GET | `/schedules` | List, newest first; `page` and `size` | 200 |
| GET | `/schedules/{id}` | Read, including the job it creates | 200 |
| PATCH | `/schedules/{id}` | Update; requires `version` | 200 |
| DELETE | `/schedules/{id}` | Delete; jobs already created are kept | 204 |
| POST | `/schedules/{id}/pause` | Stop firing | 200 |
| POST | `/schedules/{id}/resume` | Continue firing from now | 200 |
| POST | `/schedules/preview` | Next five firing times of a trigger, without saving | 200 |

Access follows the same rules as for [jobs](#who-can-do-what): the owner can do everything, another user gets 404, and an administrator can read but gets 403 for changes.

### Creating a schedule

```json
{
  "name": "nightly-report",
  "cron": "0 0 2 * * *",
  "timezone": "Asia/Kolkata",
  "overlapPolicy": "SKIP",
  "misfirePolicy": "FIRE_ONCE",
  "job": { "type": "DATA_PROCESSING", "payload": { "records": 10000, "seed": 42 }, "priority": 5 }
}
```

| Field | Rules | Default |
|---|---|---|
| `name` | Required, up to 100 characters, unique per owner | |
| `cron` | Six fields starting with seconds, or a macro such as `@daily`; at least 10 seconds between firings | |
| `intervalSeconds` | 10 to 31536000; exactly one of `cron` and `intervalSeconds` is required | |
| `timezone` | A name such as `Asia/Kolkata`; affects `cron` only | `UTC` |
| `overlapPolicy` | `SKIP`: no new job while an earlier one from this schedule is unfinished. `ALLOW`: always create one | `SKIP` |
| `misfirePolicy` | `FIRE_ONCE`: one job makes up for all missed firings. `SKIP`: firings more than 30 seconds late are dropped | `FIRE_ONCE` |
| `job` | `type`, `payload` and optionally `name`, `priority`, `timeoutSeconds`, `retry`, `concurrencyKey`, with the same rules as for submitting a job | `name`: the schedule's name |

The first firing of an interval is one interval after creation. The response, with its path in `Location`:

```json
{
  "id": "01a2a3e5-5d0c-794d-b2d3-0723c6a3b2b2",
  "ownerId": "01a2a39f-7af6-7a9c-93a1-5d0c5f7be210",
  "name": "nightly-report",
  "cron": "0 0 2 * * *",
  "intervalSeconds": null,
  "timezone": "Asia/Kolkata",
  "overlapPolicy": "SKIP",
  "misfirePolicy": "FIRE_ONCE",
  "enabled": true,
  "nextFireAt": "2026-12-23T20:30:00Z",
  "lastFiredAt": null,
  "job": {
    "name": null,
    "type": "DATA_PROCESSING",
    "payload": { "records": 10000, "seed": 42 },
    "priority": 5,
    "timeoutSeconds": 300,
    "retry": { "maxAttempts": 3, "initialDelayMs": 1000, "multiplier": 2.00, "maxDelayMs": 300000 },
    "concurrencyKey": null
  },
  "createdAt": "2026-12-23T16:20:00Z",
  "updatedAt": "2026-12-23T16:20:00Z",
  "version": 0
}
```

`lastFiredAt` is the last time a job was created. List items have the same fields without `job`. `GET /jobs?scheduleId={id}` lists the jobs that a schedule has created.

### Changing a schedule

- `PATCH` works as for jobs: absent fields stay unchanged, and an outdated `version` returns 409. A firing does not change `version`.
- Giving `cron` replaces an interval and the reverse. A changed trigger or time zone plans the next firing from now; a firing that was already overdue is dropped.
- `job` is replaced as a whole. Jobs already created do not change.
- A paused schedule has `nextFireAt` null. Resuming continues from now, without making up for firings missed in between. Repeating either action changes nothing.

### Preview

`POST /schedules/preview` takes `cron` or `intervalSeconds`, and `timezone`:

```json
{ "cron": "0 0 2 * * *", "timezone": "Asia/Kolkata" }
```
```json
{ "fireTimes": ["2026-12-23T20:30:00Z", "2026-12-24T20:30:00Z", "2026-12-25T20:30:00Z", "2026-12-26T20:30:00Z", "2026-12-27T20:30:00Z"] }
```

### Schedule error codes

| Code | Status | Meaning |
|---|---|---|
| `VALIDATION_FAILED` | 400 | See `errors`; fields of the job start with `job.` |
| `ACCESS_DENIED` | 403 | An administrator tried to change someone else's schedule |
| `NOT_FOUND` | 404 | No such schedule is visible to the caller |
| `SCHEDULE_EXISTS` | 409 | The owner already has a schedule with this name |
| `VERSION_CONFLICT` | 409 | The schedule was edited after it was read |
| `PAYLOAD_TOO_LARGE`, `SERVICE_UNAVAILABLE` | 413, 503 | As for jobs |

## Administration

These endpoints require the `ADMIN` role.

| Method | Path | Description |
|---|---|---|
| GET | `/dead-letters` | Dead letters that need a decision |
| GET | `/dead-letters/{id}` | One dead letter, with the content of a malformed message |
| POST | `/dead-letters/{id}/requeue` | Return the job to `SCHEDULED` with a new attempt allowance |
| POST | `/dead-letters/{id}/dismiss` | Close the dead letter and leave its job `DEAD` |
| GET | `/workers`, `/workers/{id}` | Status, capacity, heartbeat and live load |
| GET | `/queues` | Messages and consumers of the job and dead-letter queues |
| GET | `/stats` | Jobs by status and the oldest due job |

`GET /workers` lists the newest first, with `page`, `size` and an optional `status`:

```json
{
  "items": [
    {
      "id": "01a2a390-6c1d-7a10-b1c2-9d8e7f6a5b4c",
      "hostname": "host-1",
      "status": "ACTIVE",
      "capacity": 4,
      "runningJobs": 2,
      "startedAt": "2026-12-23T16:00:00Z",
      "lastHeartbeatAt": "2026-12-23T16:20:05Z",
      "stoppedAt": null
    }
  ],
  "page": 0,
  "size": 20,
  "totalItems": 1
}
```

Every start of a worker adds an entry. A worker without a heartbeat for 60 seconds becomes `DEAD`. If it was only cut off, it becomes `ACTIVE` again with its next heartbeat.

`GET /stats` counts the jobs of all users except deleted ones. Every status is present. `oldestDueAt` is the time at which the job that has waited longest for its dispatch was due, or null if none is waiting:

```json
{
  "jobs": { "SCHEDULED": 3, "QUEUED": 0, "RUNNING": 4, "RETRY_WAIT": 1, "SUCCEEDED": 120, "DEAD": 2, "CANCELLED": 0 },
  "oldestDueAt": null
}
```

`GET /queues` answers 503 `SERVICE_UNAVAILABLE` while RabbitMQ cannot be reached. `messages` are those waiting for a consumer, without the ones that a worker already holds:

```json
{
  "items": [
    { "name": "jobs.queue", "messages": 12, "consumers": 8 },
    { "name": "jobs.dlq", "messages": 0, "consumers": 1 }
  ]
}
```

### Dead letters

`GET /dead-letters` lists the newest first. All parameters are optional:

| Parameter | Meaning |
|---|---|
| `resolved` | `true` lists the resolved ones, including those of deleted jobs. Default `false` |
| `reason` | `ATTEMPTS_EXHAUSTED`, `NON_RETRYABLE`, `DELIVERY_LIMIT` or `MALFORMED_MESSAGE` |
| `jobId` | Only those of one job |
| `page`, `size` | As for jobs |

```json
{
  "items": [
    {
      "id": "01a2a46e-905c-72ec-b85f-f0cad69b4841",
      "reason": "ATTEMPTS_EXHAUSTED",
      "detail": "The worker stopped responding",
      "attempt": 3,
      "job": {
        "id": "01a2a46f-36a6-71ea-ae0f-48528dcea21a",
        "ownerId": "01a2a46e-4f1d-75f2-a63a-4c180656a44b",
        "name": "Nightly import",
        "type": "DATA_PROCESSING",
        "status": "DEAD"
      },
      "createdAt": "2026-12-23T19:43:26Z",
      "resolvedAt": null,
      "resolvedBy": null,
      "resolution": null
    }
  ],
  "page": 0,
  "size": 20,
  "totalItems": 1
}
```

`job.status` is the current one. `job` is null for a malformed message, whose content `GET /dead-letters/{id}` returns as `rawMessage`.

`requeue` and `dismiss` take no body and return the resolved dead letter, whose `resolution` is then `REQUEUED` or `DISMISSED`. A requeued job runs as soon as possible. It gets `maxAttempts` new attempts, which continue the old numbering, and its executions are kept.

| Code | Status | Meaning |
|---|---|---|
| `ALREADY_RESOLVED` | 409 | Requeued or dismissed before, or the owner has deleted the job |
| `NO_JOB` | 409 | A malformed message has no job to requeue; it can be dismissed |
| `INVALID_JOB_STATE` | 409 | The job is no longer `DEAD` |
| `NOT_FOUND` | 404 | No such dead letter |

## Operational endpoints

These are outside `/api/v1`. Actuator endpoints use a separate management port that is not published outside the Docker network.

| Path | Port | Access |
|---|---|---|
| `/actuator/health/liveness`, `/actuator/health/readiness` | Management | No login, no details. Control plane readiness covers PostgreSQL; worker readiness also covers RabbitMQ and its consumers |
| `/actuator/health` | Management | No login, no details. Also covers RabbitMQ and Redis |
| `/actuator/prometheus` | Management | No login; protected by network isolation |
| `/swagger-ui.html`, `/v3/api-docs` | API | Enabled only by the `dev` profile |
