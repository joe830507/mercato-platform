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
nothing is changed. In that case recreate the whole database, not just the catalog tables: the outbox
still holds the old event keys, so reloading the same sample IDs would fail.

This **deletes all local PostgreSQL data**, including IAM accounts, roles and
audit logs. Export anything you need first. Keycloak keeps its own volume and
users, so afterwards restore the accounts with the
[staff import](IAM.md) or create the first administrator again.
Read the 26.1 note under [Commands](#commands) before running `down`.

```bash
docker compose -f mercato-infra/local/compose.yaml down
docker volume rm mercato-local_mercato-postgres-18-data
docker compose -f mercato-infra/local/compose.yaml up -d
```

To load the sample catalog again, start the application with
`MERCATO_SAMPLE_DATA_ENABLED=true`. `start_iam.py` does not pass that variable to
the backend, so starting with it loads no sample data: start the jar directly.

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
