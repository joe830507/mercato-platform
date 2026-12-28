# Mercato Local Infrastructure (P0a)

One-command local Docker Compose stack for P0a development.

Included services (per `docs/mercato.md` Section 5):
- **PostgreSQL 16** (`postgres:16-alpine`) — primary database (schema-per-module)
- **Redis 7** (`redis:7-alpine`) — rate limiting & short sold-out cache
- **Keycloak 26** (`quay.io/keycloak/keycloak:26.1`, `start-dev`) — identity provider (realm setup in Item 4)
- **Grafana LGTM** (`grafana/otel-lgtm:0.44.0`) — OpenTelemetry Collector + Grafana / Tempo / Loki / Mimir

> OpenSearch (P0b) and Kafka/Redpanda (P2) are intentionally excluded from P0a. All host ports are bound to `127.0.0.1` (localhost-only).

## Default Ports & Local-Only Credentials

Copy `.env.example` to `.env` if you want to override defaults.

| Service | Host Port | Local Dev Default |
| :--- | :--- | :--- |
| PostgreSQL | `5432` | DB/User `mercato`, Password `mercato-local-dev-only` |
| Redis | `6379` | No auth (local dev only) |
| Keycloak HTTP | `8180` | Admin `admin` / `admin-local-dev-only` |
| Keycloak Management | `9000` | `/health/ready`, `/health/live` |
| Grafana UI | `3000` | `admin` / `admin` (LGTM default) |
| OTLP gRPC / HTTP | `4317` / `4318` | OpenTelemetry ingestion |

## Commands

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

# Stop and also wipe persisted local volumes
docker compose -f mercato-infra/local/compose.yaml down -v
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

## Observability & Alerting Verification (P0a)

`mercato-app` exports OTLP logs, metrics, and traces to `http://localhost:4318` by default, and `otel-lgtm` mounts three provisioned Grafana alert rules from `mercato-infra/local/grafana/provisioning/alerting/mercato-p0a-alerts.yaml` under folder `Mercato P0a`:

| Alert Rule | Metric (`increase(...[5m]) > 0`) | Loki Query Hint |
| :--- | :--- | :--- |
| `MercatoOutboxEventFailed` | `mercato_outbox_failed_total` | `{service_name="mercato-core"} \| severity_text="ERROR" \|= "Outbox event transitioned"` |
| `MercatoInventoryCommandRejected` | `mercato_inventory_command_rejected_total` | `{service_name="mercato-core"} \| severity_text="ERROR" \|= "Inventory command rejected"` |
| `MercatoAuditWriteFailed` | `mercato_audit_write_failed_total` | `{service_name="mercato-core"} \| severity_text="ERROR" \|= "AUDIT_WRITE_FAILURE"` |

```bash
# 1. Verify all 3 Grafana alert rules are provisioned
curl -fsS -u admin:admin http://localhost:3000/api/v1/provisioning/alert-rules

# 2. Verify rule evaluation health (no datasource/query errors)
curl -fsS -u admin:admin http://localhost:3000/api/prometheus/grafana/api/v1/rules

# 3. Query ERROR logs in Loki (via Grafana datasource proxy)
curl -fsS -u admin:admin -G http://localhost:3000/api/datasources/proxy/uid/loki/loki/api/v1/query_range \
  --data-urlencode 'query={service_name="mercato-core"} | severity_text="ERROR"' \
  --data-urlencode 'limit=20'
```
