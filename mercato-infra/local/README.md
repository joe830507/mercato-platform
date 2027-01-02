# Mercato Local Infrastructure (P0a)

One-command local Docker Compose stack for P0a development.

Included services (per `docs/mercato.md` Section 5):
- **PostgreSQL 18.7** (`postgres:18.7-alpine`) — primary database (schema-per-module)
- **Redis 7** (`redis:7-alpine`) — rate limiting & short sold-out cache
- **Keycloak 26.8.4** (`start-dev`), Mailpit and Prometheus for local IAM
- **Grafana LGTM** (`grafana/otel-lgtm:0.44.0`) — OpenTelemetry Collector + Grafana / Tempo / Loki / embedded Prometheus. [IAM alerts and isolated rehearsal](IAM.md#local-grafana-alerts)

> OpenSearch (P0b) and Kafka/Redpanda (P2) are intentionally excluded from P0a. All host ports are bound to `127.0.0.1` (localhost-only).

## PostgreSQL 18 upgrade

With the default project name, PostgreSQL 18 starts with a new, empty volume
(`mercato-local_mercato-postgres-18-data`). Existing PostgreSQL 16 data stays in
`mercato-local_mercato-postgres-data`. Compose does not migrate it automatically.
Keep the old volume separate. If you need its data, use a PostgreSQL 16 instance
to export it and restore the dump into PostgreSQL 18.

The [official image](https://github.com/docker-library/docs/blob/master/postgres/README.md#pgdata)
mounts the volume at `/var/lib/postgresql` and sets `PGDATA` to
`/var/lib/postgresql/18/docker`.

## Catalog V3 and existing development databases

The `catalog` V3 migration does not backfill. A database whose catalog tables are
empty upgrades in place; nothing needs to be reset. If the catalog already holds
any category, product or SKU (sample data included), the application stops at
startup with `mercato_catalog is not empty`; the migration is rolled back and
nothing is changed. Stop and have the operator decide whether the local database
is disposable. If any data must survive, plan a migration before proceeding.
For a disposable reset, recreate the whole database, not just the catalog tables: the outbox
still holds the old event keys, so reloading the same sample IDs would fail.

This **deletes all local PostgreSQL data**, including IAM accounts, roles and
audit logs, catalog, inventory, Outbox, Inbox and search indexes. Export anything you need first. Keycloak keeps its own volume and
users, so afterwards restore the accounts with the
[staff import](IAM.md) or create the first administrator again.
Read the 26.1 note under [Commands](#commands) before running `down`.

```bash
docker compose -f mercato-infra/local/compose.yaml down
docker volume rm mercato-local_mercato-postgres-18-data
docker compose -f mercato-infra/local/compose.yaml up -d
```

Search V3 empties the derived product index and adds the category index.
Catalog products are preserved. If products exist, rebuild on **one start**
before relying on search. For an empty local catalog, sample loading is optional.
`start_iam.py` forwards neither switch. Stop the other backend first. From the
repository root with JDK 25 on PATH and JAVA_HOME, default local Compose
dependencies ready, port 8080 free and database settings verified, use Bash
(override MERCATO_DB_URL, MERCATO_DB_USERNAME and MERCATO_DB_PASSWORD if needed).
This runs the default token profile without the IAM launcher's admin setup.

```bash
(cd mercato-core && ./mvnw -pl app -am -DskipTests package) || exit 1
jar=mercato-core/app/target/mercato-app-0.1.0-SNAPSHOT-exec.jar
# Existing products after Search V3
MERCATO_SEARCH_REBUILD_ON_STARTUP=true java -jar "$jar" --server.address=127.0.0.1
# Alternative for an empty local catalog only
# MERCATO_SAMPLE_DATA_ENABLED=true java -jar "$jar" --server.address=127.0.0.1
```

Verify [index convergence and alert status](../../docs/catalog/operations-baseline.md),
then stop the one-off process and resume normal startup without the switches.

## Default Ports & Local-Only Credentials

Copy `.env.example` to `.env` if you want to override defaults.

| Service | Host Port | Local Dev Default |
| :--- | :--- | :--- |
| PostgreSQL | `5432` | DB/User `mercato`, Password `mercato-local-dev-only` |
| Redis | `6379` | No auth (local dev only) |
| Keycloak HTTP | `8180` | Admin `admin` / `admin-local-dev-only` |
| Keycloak Management | `9000` | `/health/ready`, `/health/live`, `/metrics` |
| Mailpit | `8025` | Local inbox, SMTP only inside Compose |
| IAM Prometheus | `9090` | Local targets and alerts |
| Grafana UI | `3000` | `admin` / `admin` (LGTM default) |
| OTLP gRPC / HTTP | `4317` / `4318` | OpenTelemetry ingestion |

## Commands

**Existing 26.1 installation?** Before any Compose recreate or down, follow
[the migration procedure](IAM.md). The old container holds the only copy of its H2 data.
Fresh installations import both realms once. See [IAM checks and service accounts](IAM.md).

Run from repository root:

```bash
# Validate Compose file
docker compose -f mercato-infra/local/compose.yaml config --quiet

# Start stack in background
docker compose -f mercato-infra/local/compose.yaml up -d

# Check container health
docker compose -f mercato-infra/local/compose.yaml ps

# Stop and remove containers
docker compose -f mercato-infra/local/compose.yaml down

```

## Application logs in Loki

`mercato-core` sends its `INFO`, `WARN` and `ERROR` log events over OTLP to
`MERCATO_OTLP_LOGS_ENDPOINT` (default `http://localhost:4318/v1/logs`); console output
is unchanged. Turn the export off with `MANAGEMENT_LOGGING_EXPORT_OTLP_ENABLED=false`.

In Grafana, open **Explore**, choose the **Loki** data source and query:

```logql
{service_name="mercato-core"}
{service_name="mercato-core"} | severity_text="ERROR"
{service_name="mercato-core"} | correlation_id="<value of the X-Correlation-Id header>"
{service_name="mercato-core"} |= "Outbox event" | logger_name=~".*OutboxRelay"
```

Fields other than `service_name` are structured metadata: `severity_text`, `logger_name`,
`thread_name`, `trace_id`, `span_id`, `correlation_id`, `exception_type`, `exception_message`
and `exception_stacktrace`. Expand a log line to see them. `| correlation_id="<id>"` only
matches HTTP request logs; scheduled threads (such as `OutboxRelay`) include `correlation_id`
in the log message body, so query them with `|= "<id>"`.

A line's `trace_id` can be looked up in the **Tempo** data source only if that trace was
sampled. Spring Boot samples 10% of traces by default; set
`MANAGEMENT_TRACING_SAMPLING_PROBABILITY=1.0` to keep all of them while investigating locally.

Export never waits on the calling thread. Records queue in memory (2048 at most, set by
`management.opentelemetry.logging.export.max-queue-size`) and are dropped while the queue is
full, so lines written during a long outage are missing from Loki; the console still has them.
The same holds for lines written before the application context has built the OpenTelemetry SDK
and after it has closed it. Passwords, tokens, cookies, e-mail addresses and database row values
are masked by pattern matching before export, which cannot recognize every secret: do not log them.

## Inventory alerts

In Grafana, open **Alerting → Alert rules → Mercato Inventory**. The local
contact point sends firing and resolved notifications to
`inventory@example.invalid` in Mailpit. Use **Explore → Prometheus** to
inspect the OTLP metrics with `job="mercato-core"` and the JVM's `instance` label.

| Alert | Condition |
| --- | --- |
| Large adjustment | At least one adjustment tagged `size="large"` in 5 minutes. The default magnitude is 1,000 units. |
| Adjustment frequency | More than 20 adjustments in 5 minutes across all directions and sizes. |
| Overdue HELD | The oldest reservation is more than 300 seconds past its payment deadline for 5 minutes. |
| Command rejected | At least one `rejected` or `not_found` result in 5 minutes. |
| Command failed | At least one outbox transition to `FAILED` in 5 minutes for `mercato.inventory.commands.v1`. |
| Reconciliation | A nonzero mismatch count alerts immediately. No successful check in over 26 hours alerts after 5 minutes. |

The rules evaluate once a minute. Counter queries use the observed changes in
cumulative OTLP samples per JVM before summing them. As with the Catalog rules,
the window boundary follows the available samples. Shared database gauges use
the maximum fresh value. The overdue rule filters NaN and other invalid values
like the Catalog backlog rule. An evaluation with no valid samples clears its
pending condition. The last-success gauge starts at zero in each JVM, and a
successful check normally runs about a minute after startup. If every replica
restarts, the live gauges lose their previous reconciliation results. A
reported zero lasting five minutes triggers the last-success alert. Missing
telemetry by itself does not trigger an Inventory alert.

- **Command failed**. Find the failed outbox event by topic and inspect its
  last error, retry count, correlation ID and trace. If compensation exhausted
  its attempts, check the checkout, reservation and stock movements before
  coordinating recovery with the owning team.
- **Reconciliation**. For a missing success, check scheduler and database
  errors. For mismatches, capture the reconciliation findings and follow the
  owner-approved recovery steps in the inventory design. [Reconciliation procedure](../../docs/design/inventory.md#十一帳實核對)
- **Overdue HELD**. Compare the oldest overdue age and reservation count, check
  checkout state, then inspect inventory command backlog, failures and relay
  logs using the checkout's correlation ID. Verify that the affected
  reservations progress and that the oldest overdue age returns below the
  alert threshold.

`mercato_inventory_orphan_scan_total` is pending B6.

## Health Verification

```bash
# PostgreSQL
docker exec mercato-postgres pg_isready -U mercato -d mercato

# Redis
docker exec mercato-redis redis-cli ping

# Keycloak readiness
curl -fsS http://localhost:9000/health/ready

# Grafana LGTM health
curl -fsS http://localhost:3000/api/health
```
