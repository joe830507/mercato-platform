# `mercato-platform`

Distributed e-commerce platform architecture blueprint and modular monolith implementation (`P0` phase).

## Documentation (SSOT)

- Architecture & roadmap: [`docs/mercato.md`](docs/mercato.md)
- P0a test plan: [`docs/p0a-test-plan.md`](docs/p0a-test-plan.md)
- Architecture Decision Records: `docs/adr/`
- Module design notes: `docs/design/`
- Local infrastructure guide: [`mercato-infra/local/README.md`](mercato-infra/local/README.md)

## Repository Layout

```text
mercato-platform/
├── .github/workflows/ci.yml   # GitHub Actions CI (Compose validation, Jackson 3 gate, mvn verify)
├── docs/
│   ├── mercato.md             # System architecture SSOT
│   ├── p0a-test-plan.md       # P0a verification & failure scenario plan
│   └── adr/                   # Architecture Decision Records
├── mercato-core/              # Java 25 + Spring Boot 4.2.x modular monolith (Maven multi-module)
│   ├── contracts/             # Language-neutral contracts (OpenAPI, AsyncAPI, JSON Schema)
│   ├── libs/                  # Shared technical libraries (event-envelope, outbox-core, observability-starter, test-support)
│   ├── modules/               # 7 domain modules (iam, catalog, search, cart, inventory, ordering, payment)
│   ├── app/                   # Spring Boot application entrypoint & multi-schema Flyway
│   └── arch-tests/            # ArchUnit + Spring Modulith boundary verification
└── mercato-infra/
    └── local/                 # P0a Docker Compose stack (PostgreSQL 18.7, Redis 7, Keycloak, Grafana LGTM)
```

## Prerequisites

- **JDK 25 LTS** (e.g. Eclipse Temurin 25)
- **Docker** & **Docker Compose** (for local infrastructure and Testcontainers integration tests)
- No global Maven installation is required — `mercato-core/` bundles Maven Wrapper (`mvnw` / `mvnw.cmd`).

## Quick Start

### 1. Start local P0a infrastructure (one command)

PostgreSQL 18 starts with an empty volume. The old PostgreSQL 16 volume is preserved and data is not migrated automatically. See the [local upgrade notes](mercato-infra/local/README.md#postgresql-18-upgrade) before starting.

```bash
docker compose -f mercato-infra/local/compose.yaml up -d
```

To stop:

```bash
docker compose -f mercato-infra/local/compose.yaml down
```

### 2. Build and verify `mercato-core`

Linux / macOS:

```bash
cd mercato-core
./mvnw -B verify
```

Windows PowerShell (if your default `JAVA_HOME` is not JDK 25):

```powershell
$env:JAVA_HOME = '<path-to-jdk-25>'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
cd mercato-core
.\mvnw.cmd -B verify
```

### 3. Run `mercato-app` locally

With the P0a Docker Compose stack running (`127.0.0.1:5432` PostgreSQL, `127.0.0.1:6379` Redis, `127.0.0.1:4318` OTLP), install internal `-SNAPSHOT` modules into your local Maven repository first (required on a fresh checkout before `spring-boot:run`):

```bash
cd mercato-core
./mvnw -B install -DskipTests
./mvnw -pl app spring-boot:run
```

Windows PowerShell:

```powershell
cd mercato-core
.\mvnw.cmd -B install -DskipTests
.\mvnw.cmd -pl app spring-boot:run
```

Or run the packaged executable JAR after `verify`:

```bash
java -jar mercato-core/app/target/mercato-app-0.1.0-SNAPSHOT-exec.jar
```

Verify the application is healthy:

```bash
curl -fsS http://127.0.0.1:8080/actuator/health
```

To try the catalog and search APIs, start the application with `MERCATO_SAMPLE_DATA_ENABLED=true` (off by default, for local use only):

```bash
curl -fsS "http://127.0.0.1:8080/api/v1/search/products?categoryId=cat_electronics&sort=PRICE_ASC"
curl -fsS "http://127.0.0.1:8080/api/v1/products/prd_bt_headphones"
```
