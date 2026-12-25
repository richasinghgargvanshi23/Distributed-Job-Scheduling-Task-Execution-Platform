# Deployment

Docker Compose runs the complete platform on one machine: PostgreSQL, RabbitMQ, Redis, the control plane, any number of workers, Prometheus and Grafana. It is meant for development and demonstrations, [not for production](#limits).

The commands are for PowerShell and work the same in Git Bash, Linux and macOS unless noted. Run them in the project folder.

## Prerequisites

- Docker Desktop, or Docker Engine with Compose 2.24 or later. A JDK is not needed, because the images are built in containers.
- About 3 GB of free memory and 5 GB of free disk space for Docker.
- Free ports 8080, 9090 and 3000, or [other ones](#settings).

## Configure

All settings are in `.env`, which is ignored by version control. These commands create it with a random value for each required secret.

PowerShell:

```powershell
function New-Secret { $bytes = New-Object byte[] 36; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes); [Convert]::ToBase64String($bytes) -replace '[+/=]', 'x' }
if (Test-Path .env) { throw '.env exists already' }
Get-Content .env.example | ForEach-Object { if ($_ -match '^(DB_PASSWORD|REDIS_PASSWORD|RABBITMQ_PASSWORD|JWT_SECRET|GRAFANA_ADMIN_PASSWORD)=$') { "$($Matches[1])=$(New-Secret)" } else { $_ } } | Set-Content .env -Encoding ascii
```

Git Bash, Linux or macOS:

```bash
cp -n .env.example .env
for name in DB_PASSWORD REDIS_PASSWORD RABBITMQ_PASSWORD JWT_SECRET GRAFANA_ADMIN_PASSWORD; do
  sed -i.bak "s/^$name=$/$name=$(openssl rand -hex 32)/" .env
done
rm .env.bak
```

Your own `.env` decides how your copy behaves. Registration is enabled by default: `REGISTRATION_ENABLED` is `true` in `.env.example`, and also if it is not set. Set `REGISTRATION_ENABLED=false` in `.env` before other people can reach your platform. New registrations then get 403 `REGISTRATION_DISABLED`, and accounts that already exist keep working. The deployment used for the [public demonstration](#tests-of-25-december-2026) ran with registration disabled; a fresh clone does not, until you change the setting.

For an administrator account, also set `ADMIN_USERNAME`, `ADMIN_EMAIL` and `ADMIN_PASSWORD` (at least 12 characters) before the first start.

| Secret | Used by |
|---|---|
| `DB_PASSWORD` | PostgreSQL, control plane, workers |
| `RABBITMQ_PASSWORD` | RabbitMQ, control plane, workers |
| `REDIS_PASSWORD` | Redis, control plane |
| `JWT_SECRET` | Control plane. At least 32 characters |
| `ADMIN_PASSWORD` | Control plane, only to create the first administrator |
| `GRAFANA_ADMIN_PASSWORD` | Grafana |

Compose refuses to start if a required secret is empty and names it. PostgreSQL, RabbitMQ and Grafana store their password at the first start, so changing it in `.env` later has no effect on existing data.

## Start and stop

| Task | Command |
|---|---|
| Build the images and start | `docker compose up -d --build --wait` |
| Start with three workers, or change their number | `docker compose up -d --wait --scale worker=3` |
| Show the state of the containers | `docker compose ps` |
| Follow the logs of the applications | `docker compose logs -f control-plane worker` |
| Restart the applications | `docker compose restart control-plane worker` |
| Stop and keep the data | `docker compose down` |
| Stop and **delete all data** | `docker compose down -v` |

The first build downloads the dependencies and takes a few minutes. `--wait` returns when every service is healthy. The infrastructure starts first, then the control plane, which creates the schema, then the workers. Prometheus and Grafana start independently of them.

Without `--scale`, `docker compose up` returns to one worker. A worker that is removed lets its jobs finish for up to 30 seconds and hands the rest back. If you raise `WORKER_DRAIN_TIMEOUT`, raise `stop_grace_period` in `docker-compose.yml` as well.

Two control planes need two ports. Compose assigns them from a range:

```powershell
$env:CONTROL_PLANE_PORT = '8080-8081'
docker compose up -d --wait --scale control-plane=2 --scale worker=2
Remove-Item Env:CONTROL_PLANE_PORT
```

## Use

| Address | Purpose |
|---|---|
| http://localhost:8080/api/v1 | API, described in [api.md](api.md) |
| http://localhost:3000 | Grafana; log in as `admin` with `GRAFANA_ADMIN_PASSWORD` |
| http://localhost:9090/targets | Prometheus and the instances it reads |

This runs a job from PowerShell. If registration is disabled, leave out the `register` line and use an existing account:

```powershell
$api = 'http://localhost:8080/api/v1'
$account = @{ username = 'demo'; email = 'demo@example.com'; password = 'correct horse battery' } | ConvertTo-Json
Invoke-RestMethod "$api/auth/register" -Method Post -ContentType application/json -Body $account
$login = Invoke-RestMethod "$api/auth/login" -Method Post -ContentType application/json -Body $account
$headers = @{ Authorization = "Bearer $($login.accessToken)" }
$job = @{ name = 'First job'; type = 'SIMULATED'; payload = @{ durationMs = 10000 } } | ConvertTo-Json
1..20 | ForEach-Object { $submitted = Invoke-RestMethod "$api/jobs" -Method Post -Headers $headers -ContentType application/json -Body $job }
Invoke-RestMethod "$api/jobs/$($submitted.id)" -Headers $headers
```

Open the *Jobs* dashboard while the 20 jobs run. `SIMULATED` jobs need `SIMULATED_JOBS_ENABLED=true`, which `.env.example` contains.

**Swagger UI** exists in the `dev` profile only, and the containers use `prod`. To use it, run the control plane [from its JAR](../README.md#run-without-containers).

## Dashboards

Grafana loads the data source and four dashboards from [monitoring/grafana](../monitoring/grafana) when it starts. They refresh every 5 seconds. Edit the files rather than the browser; Grafana picks up changes within seconds.

| Dashboard | Shows |
|---|---|
| Jobs | Running, queued and waiting jobs; submissions, outcomes, retries, timeouts, dead letters; durations and the delay before a job starts |
| Workers | Live workers, slots and utilization; how evenly work is shared; crashes, recovered jobs, lost leases |
| Scheduling and dispatch | Schedule firings, answers of RabbitMQ to dispatched messages, queue depth, housekeeping, recovered dispatches |
| Infrastructure | Instances, PostgreSQL, RabbitMQ and Redis as the control planes see them, heap, CPU, API traffic, connection pools |

[architecture.md](architecture.md#observability-design) lists the metrics. Rates look back 20 seconds or more, so a short burst appears a little later and flatter than it was. Percentiles are estimated from histogram buckets.

To query Prometheus directly, open http://localhost:9090/query, for example with `sum by (outcome) (jobscheduler_executions_seconds_count)`.

## Networks and ports

- The API, Prometheus and Grafana are published on `127.0.0.1` only, so other computers cannot reach them. Prometheus has no login.
- PostgreSQL, RabbitMQ and Redis are not published. For a look inside, use `docker compose exec postgres psql -U jobscheduler`.
- The management ports 8081 and 8082 serve health and metrics without a login. They are reachable only from the containers.
- Prometheus and Grafana are not connected to the network of PostgreSQL and Redis.

## Public access through a Cloudflare Tunnel

> **Publicly tested on 25 December 2026.** The platform was reached over HTTPS through a Quick Tunnel. The tunnel is started only for demonstrations. It depends on the machine that runs the platform and gives no uptime guarantee.

[docker-compose.tunnel.yml](../docker-compose.tunnel.yml) describes a `cloudflared` container for a Quick Tunnel. A normal `docker compose up` does not read this file, and even with it, `cloudflared` starts only with the profile `tunnel`.

- The container shares a network with the control plane only. It cannot reach the databases, Prometheus or Grafana, and no port is published.
- Its fixed address is the `TRUSTED_PROXY`, so login limits count for each visitor rather than for all of them together. Requests from this machine come from another address and are not trusted.
- The file uses the subnet `172.30.250.0/29`. If your network already uses it, change the subnet and all addresses in the file together.

Before the tunnel is opened to others: set `REGISTRATION_ENABLED=false`, `SIMULATED_JOBS_ENABLED=false` and `HTTP_JOB_ALLOWED_HOSTS`, and use long random passwords.

Start it with two workers, and show the address, which is new at each start of `cloudflared`:

```bash
docker compose -f docker-compose.yml -f docker-compose.tunnel.yml --profile tunnel up -d --wait --scale worker=2
docker compose -f docker-compose.yml -f docker-compose.tunnel.yml --profile tunnel logs cloudflared
```

End public access with `docker compose -f docker-compose.yml -f docker-compose.tunnel.yml --profile tunnel stop cloudflared`. The platform keeps running. Without this, the tunnel comes back when Docker restarts. While it is in use, give both files with every `docker compose up`, or the control plane loses its connection to the tunnel.

### Tests of 25 December 2026

**The deployment used for the demonstration, through its public address.** It ran with registration and `SIMULATED` jobs disabled, unlike the defaults of `.env.example`. All 41 checks passed:

- The API answers over HTTPS and returns 401 without a token. Login works for an ordinary user, who gets 403 from the administrator endpoints and 404 for another user's job.
- Registration returns 403, and `SIMULATED` jobs return 400.
- Management, API documentation and monitoring paths are refused, the internal ports are closed, and `cloudflared` can reach only port 8080 of the control plane.
- After five wrong passwords the login returns 429. A forged `CF-Connecting-IP` header does not get around this. A visitor from another address is not blocked.

No job was submitted through the public address in these checks.

Afterwards, one `DATA_PROCESSING` job submitted through the public address succeeded on its first attempt, and its result was verified independently.

**A separate copy with its own database,** tested earlier that day to examine the login limits in detail. With `cloudflared` 2026.12.2, all 38 required checks passed:

| Request through the tunnel | Result |
|---|---|
| Five wrong passwords from one address | 401 each, counted for the visitor's real address |
| Then the right password from that address | 429 from the API |
| The same with `X-Forwarded-For`, `Forwarded`, `True-Client-IP`, `X-Real-IP` and similar headers | 429 from the API, in all 22 attempts |
| The right password from a different public address | 200, while the first address stayed blocked |

In addition, Cloudflare itself refused all 14 requests with a forged, malformed or repeated `CF-Connecting-IP` header (403, error 1000). They never reached the API, so they say nothing about its own limit. This is observed behaviour, not a documented guarantee: repeat the test with a separate copy after changing the version or the kind of tunnel.

A visitor with several addresses, for example IPv4 and IPv6, gets the attempts for each of them.

## Settings

[.env.example](../.env.example) lists the settings of a normal deployment. Two others are deliberately not in it:

- **`TRUSTED_PROXY`** is optional and only for the [tunnel](#public-access-through-a-cloudflare-tunnel). `docker-compose.tunnel.yml` sets it, so there is nothing to add to `.env`. Without it, which is the default, the control plane trusts no forwarded address and counts login attempts by the address of the direct connection.
- **The Spring profile** is always `prod` in the containers. A JAR started directly gets it as an argument, as in the [README](../README.md#run-without-containers).

After a change, run `docker compose up -d --wait` again. `CONTROL_PLANE_PORT`, `PROMETHEUS_PORT` and `GRAFANA_PORT` change the ports on this machine.

Each application process opens up to `DB_POOL_SIZE` connections, 10 by default, and PostgreSQL accepts 100. Lower it before running more than about eight processes.

## Data

| Volume | Content | Kept for |
|---|---|---|
| `job-scheduler_postgres-data` | Users, jobs, history | Until deleted |
| `job-scheduler_rabbitmq-data` | Messages in the queues | Until delivered |
| `job-scheduler_prometheus-data` | Metrics | 15 days or 1 GB |
| `job-scheduler_grafana-data` | Grafana's users and settings | Until deleted |

Redis stores nothing on disk; it holds only a lock and login counters.

## Troubleshooting

| Symptom | Cause and remedy |
|---|---|
| `required variable … is missing a value: Set … in .env` | The secret is empty, or there is no `.env` in this folder |
| `port is already allocated` or `ports are not available` | Another program uses the port. Change it in `.env` |
| `control-plane-1 is unhealthy`, and its log says `JWT_SECRET must be set to at least 32 bytes` | The secret is too short |
| `control-plane-1 is unhealthy`, and its log says `password authentication failed` | `DB_PASSWORD` differs from the one with which the database was created. Restore it, or delete the data with `docker compose down -v` |
| `ACCESS_REFUSED` in the logs | The same for `RABBITMQ_PASSWORD` |
| Grafana rejects the password | The same for `GRAFANA_ADMIN_PASSWORD`. `docker compose exec grafana grafana cli admin reset-admin-password <new>` sets another one |
| A worker does not start | It waits for the control plane to become healthy: `docker compose logs control-plane` |
| Jobs stay `QUEUED` | No worker is ready. Compare *Active workers* and *Ready workers* on the *Workers* dashboard |
| `SIMULATED` jobs are rejected | Set `SIMULATED_JOBS_ENABLED=true` and run `docker compose up -d` |
| A panel says *No data* | Nothing has happened yet, for example no finished attempt for a percentile. Otherwise look for a target that is down at http://localhost:9090/targets |
| Docker stops during a build | Its disk or memory is full. `docker system df` shows what uses the space |

## Limits

- **Every service runs on one machine, and the infrastructure as single instances.** If one of them fails, nothing takes over.
- **There is no TLS.** Traffic between containers and to the published ports is unencrypted, which is why these ports are bound to this machine.
- **Secrets are environment variables.** Anyone who may use Docker on this machine can read them.
- **There are no backups and no alerts.**
- **Metrics of a removed worker end with it.** Its past values stay in Prometheus.
