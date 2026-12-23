# Distributed AI Memory System (DAMS)

[![Java Version](https://img.shields.io/badge/Java-21-blue.svg)](https://www.oracle.com/java/standards/java-se/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.x-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Enterprise-red.svg)](#license)

DAMS is a distributed AI memory system that gives agents persistent long-term memory, hybrid semantic/keyword recall, and automated lifecycle management. It bridges transient LLM context windows and durable, tenant-isolated memory storage.

> **Project status:** working end-to-end **local MVP/backend**. The core pipeline (memory write -> embedding -> Weaviate/OpenSearch indexing -> hybrid retrieval -> grounded agent answer), ranking/compliance persistence, GDPR export/erasure, and CI are working. See [Current Limitations](#current-limitations) before exposing it beyond a trusted local/private environment.

## Key Features

- **Hybrid Recall**: dense vector search in Weaviate + BM25 search in OpenSearch, fused with Reciprocal Rank Fusion (RRF) and heuristic re-ranking.
- **Async Write Path**: Kafka events (`memory.ingested`, `memory.versioned`) drive embedding and indexing in Weaviate and OpenSearch.
- **Agent Orchestration**: agent-service retrieves context from retrieval-service over gRPC, optionally calls OpenAI chat completions, and publishes extracted memories back to memory-service.
- **Memory Lifecycle**: ranking-engine updates importance scores and retrieval counters in PostgreSQL; pruning-engine soft-deletes and hard-deletes eligible memories.
- **Multi-Tenant Isolation**: tenant/user context is enforced in application queries and PostgreSQL row-level security (RLS).
- **Compliance**: GDPR export, erasure orchestration, audit logging, and downstream vector/search deletion events.
- **Local-First AI**: deterministic local embeddings and grounded agent responses work without external credentials; OpenAI can be enabled via environment flags.

## Architecture

DAMS is built on **Java 21** and **Spring Boot 3.3**.

```mermaid
graph TD
    Client((Client App / Agent))
    Gateway[Gateway :8080]
    Auth[Auth Service :8081]
    MemorySvc[Memory Service :8082]
    RetrievalSvc[Retrieval Service :8083 / gRPC :9090]
    EmbeddingSvc[Embedding Service :8084]
    ComplianceSvc[Compliance Service :8085]
    AgentSvc[Agent Service :8086]
    RankingSvc[Ranking Engine :8087]
    PruningSvc[Pruning Engine :8088]

    DB[(PostgreSQL + RLS)]
    Vector[(Weaviate :8089)]
    Search[(OpenSearch :9200)]
    Kafka{{Apache Kafka :29092}}
    Redis[(Redis :6379)]

    Client -->|REST + JWT| Gateway
    Gateway -->|Verify JWT| Auth
    Gateway --> Redis
    Gateway --> MemorySvc
    Gateway --> RetrievalSvc
    Gateway --> EmbeddingSvc
    Gateway --> ComplianceSvc
    Gateway --> AgentSvc

    MemorySvc --> DB
    MemorySvc -->|memory.ingested / versioned| Kafka
    Kafka --> EmbeddingSvc
    EmbeddingSvc -->|embedding.completed| Kafka
    Kafka --> RetrievalSvc
    RetrievalSvc --> Vector
    RetrievalSvc --> Search
    RetrievalSvc --> DB
    RetrievalSvc -.-> Redis
    RetrievalSvc -->|memory.retrieved| Kafka

    AgentSvc -->|gRPC retrieve| RetrievalSvc
    AgentSvc -->|memory.create.requested| Kafka
    Kafka --> MemorySvc
    AgentSvc -->|conversation events| Kafka

    Kafka --> RankingSvc
    RankingSvc --> DB

    Kafka --> ComplianceSvc
    ComplianceSvc --> DB
    ComplianceSvc -->|vector/search deletion| Kafka

    PruningSvc --> DB
    PruningSvc -->|memory.pruned| Kafka
    Kafka --> RetrievalSvc
```

### Services

| Service | Port(s) | Responsibility |
| :--- | :--- | :--- |
| **Gateway** | `8080` | JSON Web Token (JWT) validation, tenant header injection, per-tenant rate limiting, and routing. |
| **Auth Service** | `8081` | JWT token issuance/refresh and memory ACL helpers. |
| **Memory Service** | `8082` | Memory CRUD, versioning, conflict detection, ingestion consumer, and memory event publishing. |
| **Retrieval Service** | `8083`, gRPC `9090` | Hybrid Weaviate/OpenSearch search, RRF fusion, query rewrite, re-ranking, context budgeting, and `memory.retrieved` publishing. |
| **Embedding Service** | `8084` | Embedding generation (OpenAI or local hashed fallback), embedding API, and `memory.ingested`/`memory.versioned` consumer. |
| **Compliance Service** | `8085` | GDPR export/erasure orchestration, audit log persistence, and deletion event publishing. |
| **Agent Service** | `8086` | Conversation orchestration, gRPC retrieval, OpenAI/local grounded response, and memory extraction events. |
| **Ranking Engine** | `8087` | Importance scoring and retrieval counter persistence. |
| **Pruning Engine** | `8088` | Scheduled pruning candidate selection, soft delete, hard delete, and pruning queue entries. |

All services expose health and Actuator endpoints, for example:
`http://localhost:8082/actuator/health` and `http://localhost:8082/actuator/prometheus`.

### Infrastructure

`docker-compose.yml` starts the supporting infrastructure (application services are run separately):

| Component | Host port | Notes |
| :--- | :--- | :--- |
| PostgreSQL 16 | `5432` | Primary database (`aimemory`), Flyway migrations, RLS policies |
| Redis 7.2 | `6379` | Caching / rate limiting support |
| Weaviate 1.24 | `8089` | Vector storage and `nearVector` search |
| OpenSearch 2.12 | `9200` | BM25 text search and deletions |
| Kafka | `29092` | Host listener for services (`kafka:9092` internally) |
| Schema Registry | `8090` | Kafka schema registry |
| Jaeger | `16686` UI / `4317` OTLP | Tracing UI and collector |
| ZooKeeper | internal | Kafka coordination |

### Kafka Topics

| Topic | Producer(s) | Consumer(s) |
| :--- | :--- | :--- |
| `memory.ingested` | memory-service | embedding-service, retrieval-service cache, ranking-engine |
| `memory.versioned` | memory-service | embedding-service, retrieval-service cache |
| `memory.create.requested` | agent-service | memory-service ingestion consumer |
| `embedding.requested` | embedding-service | embedding-service request consumer |
| `embedding.completed` | embedding-service | retrieval-service indexer |
| `memory.retrieved` | retrieval-service | ranking-engine |
| `memory.pruned` | pruning-engine | retrieval-service indexer |
| `compliance.vector-deletion` | compliance-service | retrieval-service indexer |
| `compliance.search-deletion` | compliance-service | retrieval-service indexer |
| `audit.event` | compliance-service | compliance-service audit consumer |

## Getting Started

### Prerequisites

- JDK 21+
- Docker Desktop (or Docker Engine with Compose)
- Gradle wrapper is included; no separate Gradle install is required.

### 1. Start infrastructure

```bash
docker compose up -d
```

Wait until PostgreSQL is healthy and Kafka/Weaviate/OpenSearch are ready. Use `docker compose ps` to check status.

### 2. Build and test

Linux/macOS:

```bash
./gradlew test
./gradlew bootJar
```

Windows:

```powershell
.\gradlew.bat test
.\gradlew.bat bootJar
```

### 3. Run the services

For development, run each service with the Gradle bootRun task:

```bash
./gradlew :memory-service:bootRun
./gradlew :embedding-service:bootRun
./gradlew :retrieval-service:bootRun
./gradlew :agent-service:bootRun
./gradlew :ranking-engine:bootRun
./gradlew :pruning-engine:bootRun
./gradlew :compliance-service:bootRun
./gradlew :auth-service:bootRun
./gradlew :gateway:bootRun
```

For a longer-running local setup, run the built boot JARs instead of Gradle:

```bash
java -jar memory-service/build/libs/memory-service-1.0.0.jar
java -jar embedding-service/build/libs/embedding-service-1.0.0.jar
java -jar retrieval-service/build/libs/retrieval-service-1.0.0.jar
java -jar agent-service/build/libs/agent-service-1.0.0.jar
java -jar ranking-engine/build/libs/ranking-engine-1.0.0.jar
java -jar pruning-engine/build/libs/pruning-engine-1.0.0.jar
java -jar compliance-service/build/libs/compliance-service-1.0.0.jar
java -jar auth-service/build/libs/auth-service-1.0.0.jar
java -jar gateway/build/libs/gateway-1.0.0.jar
```

Minimum set for the core write -> retrieve -> agent flow: **memory-service, embedding-service, retrieval-service, agent-service**. Start ranking/pruning/compliance for lifecycle and compliance behavior, and auth/gateway when using JWT-based access.

`start.ps1` / `start.sh` only start infrastructure and build the project; they do not launch every service.

### 4. Verify health

```bash
curl http://localhost:8082/actuator/health
curl http://localhost:8083/actuator/health
curl http://localhost:8084/actuator/health
curl http://localhost:8086/actuator/health
```

## Quick API Walkthrough

Direct service access uses tenant/user headers. Use the same tenant/user values for a conversation:

```bash
export TENANT="11111111-1111-1111-1111-111111111111"
export USER="22222222-2222-2222-2222-222222222222"
export CONV="33333333-3333-3333-3333-333333333333"

# 1. Create a memory
curl -s -X POST http://localhost:8082/api/v1/memories \
  -H "Content-Type: application/json" \
  -H "X-Tenant-Id: $TENANT" \
  -H "X-User-Id: $USER" \
  -H "X-User-Roles: ROLE_USER" \
  -d '{
    "content": "The user prefers dark mode and lives in Seattle.",
    "memoryType": "SEMANTIC",
    "sourceConversationId": "'"$CONV"'",
    "sourceSessionId": "'"$CONV"'"
  }'

# 2. Wait briefly for Kafka -> embedding -> Weaviate/OpenSearch indexing, then retrieve
curl -s -X POST http://localhost:8083/api/v1/retrieval \
  -H "Content-Type: application/json" \
  -H "X-Tenant-Id: $TENANT" \
  -H "X-User-Id: $USER" \
  -d '{"query": "Where does the user live?", "tokenBudget": 2048}'

# 3. Ask the agent (uses gRPC retrieval + configured LLM or local grounded fallback)
curl -s -X POST http://localhost:8086/api/v1/agent/converse \
  -H "Content-Type: application/json" \
  -H "X-Tenant-Id: $TENANT" \
  -H "X-User-Id: $USER" \
  -d '{"message": "Where does the user live?", "conversationId": "'"$CONV"'"}'
```

If using the gateway (`http://localhost:8080`), obtain a JWT first and send it as `Authorization: Bearer <token>`; the gateway validates it and injects tenant/user/role headers for downstream services:

```bash
curl -s -X POST http://localhost:8080/auth/token \
  -H "Content-Type: application/json" \
  -d '{
    "tenantId": "11111111-1111-1111-1111-111111111111",
    "userId": "22222222-2222-2222-2222-222222222222",
    "roles": ["ROLE_USER"]
  }'
```

## Configuration

Common environment variables (defaults in parentheses):

| Variable | Used by | Description |
| :--- | :--- | :--- |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USERNAME` / `DB_PASSWORD` | Java services | PostgreSQL connection (`localhost`, `5432`, `aimemory`, `postgres`, `postgres`) |
| `KAFKA_BOOTSTRAP_SERVERS` | Java services | Kafka bootstrap server (`localhost:29092`) |
| `REDIS_HOST` / `REDIS_PORT` | caching/rate-limit services | Redis connection (`localhost`, `6379`) |
| `WEAVIATE_HOST` / `WEAVIATE_PORT` / `WEAVIATE_SCHEME` | retrieval-service | Vector store connection (`localhost`, `8089`, `http`) |
| `OPENSEARCH_HOST` / `OPENSEARCH_PORT` / `OPENSEARCH_SCHEME` | retrieval-service | Sparse search connection (`localhost`, `9200`, `http`) |
| `EMBEDDING_SERVICE_URL` | retrieval-service | Embedding service URL (`http://localhost:8084`) |
| `RETRIEVAL_GRPC_ADDRESS` | agent-service | Retrieval gRPC address (`static://localhost:9090`) |
| `AUTH_SERVICE_URI`, `MEMORY_SERVICE_URI`, `RETRIEVAL_SERVICE_URI`, `EMBEDDING_SERVICE_URI`, `COMPLIANCE_SERVICE_URI`, `AGENT_SERVICE_URI` | gateway | Downstream route targets |
| `JWT_SECRET` | auth-service, gateway | HMAC secret; must match across both services and be 32+ bytes in non-local use |
| `OPENAI_API_KEY` | agent-service, embedding-service | Optional OpenAI key |
| `LLM_ENABLED` | agent-service | `true` to call OpenAI chat completions (`false` default: grounded local response) |
| `OPENAI_API_ENABLED` | embedding-service | `true` to call OpenAI embeddings (`false` default: deterministic local hashed embedding) |
| `LLM_MODEL` | agent-service | Chat model (`gpt-4o-mini` default) |
| `OPENAI_API_URL` | agent-service, embedding-service | Override OpenAI endpoint URL |

**AI quality note:** with OpenAI flags disabled, embeddings are lexical hashed bag-of-words vectors (not semantic) and the agent returns a deterministic summary of retrieved memories. Enable OpenAI for real semantic recall and natural language answers in personal use.

## Security & Compliance

- **Tenant isolation**: application queries are tenant-scoped and PostgreSQL RLS policies are applied to tenant tables.
- **JWT claims**: `tenantId`, `userId`, and `roles` are extracted from validated JWTs at the gateway; downstream requests use `X-Tenant-Id`, `X-User-Id`, and `X-User-Roles` headers.
- **Audit logging**: `audit.event` Kafka messages are persisted to `audit_log` by compliance-service.
- **GDPR**:
  - `GET /api/v1/gdpr/export/{userId}` exports memories, versions, conflicts, and audit events.
  - `POST /api/v1/gdpr/erasure` soft-deletes the user's memories, records a compliance request, publishes audit/deletion events, and removes data from Weaviate/OpenSearch asynchronously.
  - `GET /api/v1/gdpr/erasure/{requestId}` reads request status from PostgreSQL.

> **Local-only security warning:** auth-service `/auth/token` issues tokens for arbitrary tenant/user IDs without verifying credentials. Default database credentials, JWT secret, and plaintext HTTP are intended for local development only. Do not expose services directly to the public internet; use localhost, a private network/VPN, or place them behind an authenticated TLS reverse proxy. Change `JWT_SECRET` and database credentials for any shared deployment.

## Current Limitations

- **No frontend/UI**; this repository contains backend services and REST/gRPC APIs.
- **Demo-grade authentication**: no user registration, password/OAuth login, tenant administration, or key rotation.
- **Placeholder AI stages**: HyDE query rewriting is a simple template, re-ranking is keyword-overlap scoring (not a cross-encoder), and summarization creates an ID without persisting a semantic memory.
- **Incomplete batch operations**: the reindex batch reader currently returns an empty chunk.
- **Local deployment shape**: `docker-compose.yml` runs infrastructure only; application services are started via Gradle/JARs. Kubernetes manifests exist but have not been deployed/tested end-to-end in a cluster.
- **Personal scale target**: suitable for a few agents (for example 4-5 agents) on one machine (16 GB RAM recommended). It is not hardened for production HA, multi-node failover, or internet-facing multi-tenant use.

## Observability

- Health/metrics: Spring Actuator at `/actuator/health` and `/actuator/prometheus` on each service.
- Prometheus config and a Grafana dashboard are available under `k8s/`.
- Jaeger UI: `http://localhost:16686` (OTLP collector on `4317`).

## Testing

```bash
./gradlew test
./gradlew bootJar
```

CI runs on every push to `main` (compile, tests, boot JAR build, checkstyle job, security scan, Docker build). Note that most tests are unit/mock-based; the end-to-end flow should also be smoke-tested with the infrastructure running.

## Documentation

- [Technical Specification](PRD.md) - Functional requirements and design patterns.
- [docs/adr/](docs/adr/) - Architecture Decision Records.
- [docs/runbooks/](docs/runbooks/) - Operational guides for reindexing and compliance.

## Contributing

Please see `CLAUDE.md` for development guidelines, coding standards, and build commands.

---

© 2026 AI Memory Systems Enterprise. All rights reserved.
