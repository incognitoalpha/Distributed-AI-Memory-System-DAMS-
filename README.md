# Distributed AI Memory System (DAMS)

[![Java Version](https://img.shields.io/badge/Java-21-blue.svg)](https://www.oracle.com/java/standards/java-se/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.x-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Enterprise-red.svg)](#license)

DAMS is a distributed AI memory system that gives agents persistent long-term memory, hybrid semantic/keyword recall, and automated lifecycle management. It bridges transient LLM context windows and durable, tenant-isolated memory storage.

> **Project status:** working end-to-end **local MVP** with a bundled web UI, OpenAPI/Swagger documentation, a Python SDK, real account authentication, local-first AI stages (with optional Ollama/OpenAI/Groq/Gemini providers), batch reindexing, pruning, and semantic summarization persistence. See [Current Limitations](#current-limitations) before exposing it beyond a trusted local/private environment.

## Key Features

- **Real Authentication & Tenancy**: persisted tenants/users, BCrypt password hashing, self-service workspace registration, login, single-use persisted refresh-token rotation with reuse detection, logout/logout-all, admin user/role/tenant management, and JWT signing-key rotation.
- **Bundled Web UI**: static single-page app served by the gateway at `/` for auth, memories, retrieval, agent chat, admin users/tenant, GDPR, embedding models/reindex, and pruning actions (no CDN or frontend build step).
- **API Docs & SDK**: OpenAPI 3.0 specification at `/openapi.yaml`, Swagger UI at `/swagger-ui/index.html`, and a zero-dependency Python SDK under `sdk/python/`.
- **Hybrid Recall**: dense vector search in Weaviate + BM25 search in OpenSearch, fused with Reciprocal Rank Fusion (RRF), HyDE query rewriting, and hybrid semantic/feature re-ranking.
- **Local-First AI (with optional providers)**: deterministic local embeddings (lexical + bigrams + character trigrams + curated concepts), local HyDE expansion, hybrid re-ranking, and grounded extractive agent answers with citations work without external credentials. Optional local Ollama or API-key providers (OpenAI, Groq, Google Gemini) can be enabled via environment variables for chat/HyDE; Gemini can also be used explicitly for embeddings. No cloud calls happen unless you configure a provider/key.
- **Async Write Path**: Kafka events (`memory.ingested`, `memory.versioned`) drive embedding and indexing in Weaviate and OpenSearch.
- **Agent Orchestration**: agent-service retrieves context from retrieval-service over gRPC, uses the configured LLM provider (or local grounded mode), and publishes extracted memories back to memory-service.
- **Memory Lifecycle**: ranking-engine updates importance scores and retrieval counters in PostgreSQL; pruning-engine soft-deletes, hard-deletes, and summarizes memories through both scheduled and manual REST triggers. Summarization persists a real `SEMANTIC` memory that re-enters the embedding/indexing pipeline.
- **Batch Reindexing**: reindex job reads all memories, re-embeds them with the active model, and updates Weaviate + PostgreSQL model version/dimension. Triggered via REST or `reindex.triggered` Kafka events.
- **Multi-Tenant Isolation**: tenant/user context is enforced in application queries and PostgreSQL row-level security (RLS).
- **Compliance**: GDPR export, erasure orchestration, audit logging, and downstream vector/search deletion events.

## Architecture

DAMS is built on **Java 21** and **Spring Boot 3.3**.

```mermaid
graph TD
    Client((Client App / Web UI / SDK))
    Gateway[Gateway :8080<br/>UI, OpenAPI, Swagger, JWT, routing]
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
    Ollama[(Optional local Ollama)]

    Client -->|REST + JWT| Gateway
    Gateway -->|Verify JWT| Auth
    Gateway --> Redis
    Gateway --> MemorySvc
    Gateway --> RetrievalSvc
    Gateway --> EmbeddingSvc
    Gateway --> ComplianceSvc
    Gateway --> AgentSvc
    Gateway --> PruningSvc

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
    AgentSvc -.-> Ollama

    EmbeddingSvc -.-> Ollama

    Kafka --> RankingSvc
    RankingSvc --> DB

    Kafka --> ComplianceSvc
    ComplianceSvc --> DB
    ComplianceSvc -->|vector/search deletion| Kafka

    PruningSvc --> DB
    PruningSvc -->|memory.pruned / memory.ingested| Kafka
    Kafka --> RetrievalSvc
```

### Services

| Service | Port(s) | Responsibility |
| :--- | :--- | :--- |
| **Gateway** | `8080` | Serves the static web UI, OpenAPI spec, Swagger UI, JWT validation, tenant/role header injection, per-tenant rate limiting, and routing. |
| **Auth Service** | `8081` | Tenant/user persistence, BCrypt credentials, registration/login, refresh-token rotation/revocation, JWT issuance with key IDs, and admin user/tenant management. |
| **Memory Service** | `8082` | Memory CRUD/listing, versioning, conflict detection, ingestion consumer, and memory event publishing. Owns Flyway migrations (`V1`–`V9`, including auth tables). |
| **Retrieval Service** | `8083`, gRPC `9090` | Hybrid Weaviate/OpenSearch search, RRF fusion, HyDE query rewrite, hybrid semantic/feature re-ranking, context budgeting, and `memory.retrieved` publishing. |
| **Embedding Service** | `8084` | Deterministic local hashed embeddings plus optional Ollama/OpenAI/Gemini providers, embedding API, `memory.ingested`/`memory.versioned` consumer, and batch reindex job. |
| **Compliance Service** | `8085` | GDPR export/erasure orchestration, audit log persistence, and deletion event publishing. |
| **Agent Service** | `8086` | Conversation orchestration, gRPC retrieval, provider-selectable responses (`auto`/`local`/`openai`/`ollama`/`groq`/`gemini`) with citations, and memory extraction events. |
| **Ranking Engine** | `8087` | Importance scoring and retrieval counter persistence. |
| **Pruning Engine** | `8088` | Scheduled and manual pruning (soft delete, hard delete), single-memory deletion, cluster summarization with real semantic-memory persistence, and pruning queue entries. |

All services expose health and Actuator endpoints, for example:
`http://localhost:8082/actuator/health` and `http://localhost:8082/actuator/prometheus`.
Gateway-served service health routes are also available for auth, embedding, and agent
(`/auth/health`, `/api/v1/embedding-models/health`, `/api/v1/agent/health`).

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
| `memory.ingested` | memory-service, pruning-engine (summaries) | embedding-service, retrieval-service cache, ranking-engine |
| `memory.versioned` | memory-service | embedding-service, retrieval-service cache |
| `memory.create.requested` | agent-service | memory-service ingestion consumer |
| `embedding.requested` | embedding-service | embedding-service request consumer |
| `embedding.completed` | embedding-service | retrieval-service indexer |
| `reindex.triggered` | embedding-service (model switch) | embedding-service reindex consumer |
| `memory.retrieved` | retrieval-service | ranking-engine |
| `memory.pruned` | pruning-engine | retrieval-service indexer |
| `compliance.vector-deletion` | compliance-service | retrieval-service indexer |
| `compliance.search-deletion` | compliance-service | retrieval-service indexer |
| `audit.event` | compliance-service | compliance-service audit consumer |

## Getting Started

### Prerequisites

- JDK 21+
- Docker Desktop (or Docker Engine with Compose)
- Python 3.8+ (only for the optional Python SDK/examples)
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

Minimum set for the core authenticated write -> retrieve -> agent flow: **memory-service, embedding-service, retrieval-service, agent-service, auth-service, gateway**. Start ranking/pruning/compliance for lifecycle and compliance behavior.

**Startup order note:** memory-service owns Flyway migrations (`V1`–`V9`), including the auth tables. Start it first (or wait for it to finish migrating) before using auth-service endpoints; auth-service runs with `ddl-auto: none` so it can boot in any order but needs the schema for account operations.

**Time zone note:** service entry points set the JVM default time zone to UTC. This avoids PostgreSQL connection failures on hosts with legacy JVM zone IDs such as `Asia/Calcutta`; no extra JVM flag is required. If you run a service through a custom launcher, you can also pass `-Duser.timezone=UTC`.

`start.ps1` / `start.sh` only start infrastructure and build the project; they do not launch every service.

### 4. Verify health

```bash
curl http://localhost:8082/actuator/health
curl http://localhost:8083/actuator/health
curl http://localhost:8084/api/v1/embedding-models/health
curl http://localhost:8086/api/v1/agent/health
curl http://localhost:8081/auth/health
curl http://localhost:8080/actuator/health
```

## Web UI, API Docs, and SDK

With the gateway running, open:

| Resource | URL |
| :--- | :--- |
| Web UI | `http://localhost:8080/` |
| OpenAPI 3.0 spec | `http://localhost:8080/openapi.yaml` |
| Swagger UI | `http://localhost:8080/swagger-ui/index.html` (or `/swagger-ui.html`) |

The web UI is a static vanilla-JavaScript app under `gateway/src/main/resources/static/` and uses the same public API as the SDK. It supports registration/login, refresh-token handling, memory management, retrieval, agent chat, admin users/tenant management, GDPR export/erasure, embedding model viewing/switching/reindex, and pruning actions.

Python SDK (no third-party dependencies):

```python
from dams_client import DamsClient

client = DamsClient("http://localhost:8080")
client.register(tenant_name="Acme Labs", email="ada@example.com", password="s3cret-pass-123")
created = client.create_memory("I live in Seattle and prefer tea over coffee.")
client.wait_until_indexed(created["memoryId"])
print(client.retrieve("Where do I live?")["memories"])
print(client.converse("What do you remember about my preferences?")["response"])
```

See [`sdk/python/README.md`](sdk/python/README.md) for the full method list. Run the end-to-end example against a running stack with `python sdk/python/example.py`, and the offline SDK tests with `python -m unittest discover -s sdk/python -p "test_*.py" -v`.

## Quick API Walkthrough

The gateway is the primary entry point. Register a workspace and its first admin user, then use the returned bearer access token:

```bash
# 1. Register a tenant workspace + first admin user (first user gets ROLE_ADMIN + ROLE_USER)
curl -s -X POST http://localhost:8080/auth/register \
  -H "Content-Type: application/json" \
  -d '{
    "tenantName": "Acme Labs",
    "email": "ada@example.com",
    "password": "s3cret-pass-123",
    "displayName": "Ada"
  }'

# Response contains accessToken, refreshToken, user, tenant. Capture accessToken:
export TOKEN="<accessToken>"
export CONV="33333333-3333-3333-3333-333333333333"

# 2. Inspect the authenticated profile
curl -s http://localhost:8080/auth/me -H "Authorization: Bearer $TOKEN"

# 3. Create a memory
curl -s -X POST http://localhost:8080/api/v1/memories \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{
    "content": "The user prefers dark mode and lives in Seattle.",
    "memoryType": "SEMANTIC",
    "sourceConversationId": "'"$CONV"'",
    "sourceSessionId": "'"$CONV"'"
  }'

# 4. Wait briefly for Kafka -> embedding -> Weaviate/OpenSearch indexing, then retrieve
curl -s -X POST http://localhost:8080/api/v1/retrieval \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"query": "Where does the user live?", "tokenBudget": 2048}'

# 5. Ask the agent (uses gRPC retrieval + configured LLM or local grounded fallback)
curl -s -X POST http://localhost:8080/api/v1/agent/converse \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"message": "Where does the user live?", "conversationId": "'"$CONV"'"}'
```

Auth token lifecycle endpoints through the gateway:

- `POST /auth/login` with `{ "email", "password" }` returns a new access/refresh pair.
- `POST /auth/refresh` with `{ "refreshToken" }` rotates the refresh token (old token is revoked; reuse revokes all sessions for that user).
- `POST /auth/logout` with `{ "refreshToken" }` revokes that refresh token (idempotent).
- `POST /auth/logout-all` with `Authorization: Bearer <token>` revokes all refresh tokens for the current user.

Admin-only endpoints (require `ROLE_ADMIN`):

- `GET /auth/users`, `POST /auth/users`, `PUT /auth/users/{userId}/roles`, `DELETE /auth/users/{userId}` (deactivate)
- `PUT /auth/tenant`
- `POST /api/v1/pruning/run`, `POST /api/v1/pruning/hard-delete`, `POST /api/v1/pruning/memories/{memoryId}/soft-delete`

Direct service access (bypassing the gateway, for local debugging only) still uses tenant/user headers. The gateway strips client-supplied identity headers and injects them from the validated JWT. Use the same tenant/user values for a conversation:

```bash
export TENANT="11111111-1111-1111-1111-111111111111"
export USER="22222222-2222-2222-2222-222222222222"

curl -s -X POST http://localhost:8082/api/v1/memories \
  -H "Content-Type: application/json" \
  -H "X-Tenant-Id: $TENANT" \
  -H "X-User-Id: $USER" \
  -H "X-User-Roles: ROLE_USER" \
  -d '{
    "content": "The user prefers dark mode and lives in Seattle.",
    "memoryType": "SEMANTIC",
    "sourceConversationId": "33333333-3333-3333-3333-333333333333",
    "sourceSessionId": "33333333-3333-3333-3333-333333333333"
  }'
```

## Reindexing, Embedding Models, and Pruning

Embedding model API (gateway-protected):

- `GET /api/v1/embedding-models/current` — returns the active model name/version/dimension.
- `POST /api/v1/embedding-models/reindex` — runs the batch reindex job synchronously for the active model, updating Weaviate and PostgreSQL `embedding_model_version`/dimension for each memory.
- `POST /api/v1/embedding-models/switch` with `{ "modelName", "modelVersion", "dimension" }` — switches the active in-memory model and publishes `reindex.triggered`; embedding-service consumes the event and runs the reindex job. Reindex runs re-read the active model on each execution, so repeated runs and model switches are handled correctly.

Pruning API (gateway-protected; admin-only when the gateway supplies roles):

- `GET /api/v1/pruning/status` — thresholds and queue/memory counters.
- `POST /api/v1/pruning/run` — runs pruning decisions + soft delete (tenant-scoped through the gateway).
- `POST /api/v1/pruning/hard-delete` — permanently deletes eligible soft-deleted memories.
- `POST /api/v1/pruning/memories/{memoryId}/soft-delete` — soft-deletes one memory.
- `POST /api/v1/pruning/summarize` with `{ "memoryIds": [...], "sourceConversationId"?: "...", "pruneSources"?: true }` — summarizes memories into a persisted `SEMANTIC` memory row + version row and publishes `memory.ingested` so the summary is embedded and retrievable like any other memory.

## Configuration

Common environment variables (defaults in parentheses):

| Variable | Used by | Description |
| :--- | :--- | :--- |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USERNAME` / `DB_PASSWORD` | Java services | PostgreSQL connection (`localhost`, `5432`, `aimemory`, `postgres`, `postgres`) |
| `KAFKA_BOOTSTRAP_SERVERS` | Java services | Kafka bootstrap server (`localhost:29092`) |
| `REDIS_HOST` / `REDIS_PORT` | gateway, embedding/retrieval services | Redis connection (`localhost`/`127.0.0.1`, `6379`) |
| `WEAVIATE_HOST` / `WEAVIATE_PORT` / `WEAVIATE_SCHEME` | retrieval-service | Vector store connection (`localhost`, `8089`, `http`) |
| `OPENSEARCH_HOST` / `OPENSEARCH_PORT` / `OPENSEARCH_SCHEME` | retrieval-service | Sparse search connection (`localhost`, `9200`, `http`) |
| `EMBEDDING_SERVICE_URL` | retrieval-service | Embedding service URL (`http://localhost:8084`) |
| `RETRIEVAL_GRPC_ADDRESS` | agent-service | Retrieval gRPC address (`static://localhost:9090`) |
| `AUTH_SERVICE_URI`, `MEMORY_SERVICE_URI`, `RETRIEVAL_SERVICE_URI`, `EMBEDDING_SERVICE_URI`, `COMPLIANCE_SERVICE_URI`, `AGENT_SERVICE_URI`, `PRUNING_SERVICE_URI` | gateway | Downstream route targets (`http://127.0.0.1:8081` … `:8088`) |
| `JWT_SECRET` | auth-service, gateway | HMAC signing secret; must match across both services and be 32+ bytes in non-local use |
| `JWT_KEY_ID` | auth-service | Key ID embedded in issued JWTs (`v1`) |
| `JWT_PREVIOUS_SECRETS` | auth-service, gateway | Comma-separated previous signing secrets accepted during key rotation (empty default) |
| `JWT_EXPIRY_SECONDS` / `JWT_REFRESH_EXPIRY_SECONDS` | auth-service | Access token TTL (`3600`) and refresh token TTL (`2592000`, 30 days) |
| `EMBEDDING_PROVIDER` | embedding-service | `auto` (default), `local`, `ollama`, `openai`, or `gemini` (Gemini embeddings require explicit `EMBEDDING_PROVIDER=gemini`) |
| `EMBEDDING_MODEL_NAME` / `EMBEDDING_MODEL_VERSION` / `EMBEDDING_MODEL_DIMENSION` | embedding-service, pruning-engine | Model metadata (`text-embedding-3-small`, `v1`, `1536`) |
| `HYDE_PROVIDER` | retrieval-service | `auto` (default), `local`, `openai`, `ollama`, `groq`, or `gemini` |
| `LLM_PROVIDER` | agent-service | `auto` (default), `local`, `openai`, `ollama`, `groq`, or `gemini` |
| `OLLAMA_ENABLED` | embedding, retrieval, agent services | `true` to allow local Ollama calls (`false` default) |
| `OLLAMA_BASE_URL` | embedding, retrieval, agent services | Ollama base URL (`http://localhost:11434`) |
| `OLLAMA_EMBEDDING_MODEL` / `OLLAMA_CHAT_MODEL` | embedding-service / retrieval, agent services | Ollama model names (`OLLAMA_EMBEDDING_MODEL` empty by default; `OLLAMA_CHAT_MODEL` `llama3.2`) |
| `OLLAMA_TIMEOUT_SECONDS` | embedding-service | Ollama embedding request timeout (`30`) |
| `OPENAI_API_ENABLED` | embedding, retrieval, agent services | `true` to call OpenAI APIs (`false` default) |
| `LLM_ENABLED` | agent-service | Alias for enabling OpenAI chat when `OPENAI_API_ENABLED` is unset (`false` default) |
| `OPENAI_API_KEY` | embedding, retrieval, agent services | Optional OpenAI API key |
| `OPENAI_API_URL` | embedding, retrieval, agent services | Override OpenAI endpoint URL |
| `GROQ_API_KEY` | retrieval, agent services | Optional Groq API key; setting it enables Groq for chat/HyDE in `auto` mode |
| `GROQ_CHAT_URL` / `GROQ_CHAT_MODEL` | retrieval, agent services | Groq OpenAI-compatible chat endpoint and model (`https://api.groq.com/openai/v1/chat/completions`, `openai/gpt-oss-20b`) |
| `GEMINI_API_KEY` | embedding, retrieval, agent services | Optional Google Gemini API key; setting it enables Gemini for chat/HyDE in `auto` mode (embeddings only when `EMBEDDING_PROVIDER=gemini`) |
| `GEMINI_BASE_URL` / `GEMINI_CHAT_MODEL` | embedding, retrieval, agent services | Gemini API base (`https://generativelanguage.googleapis.com/v1beta`) and chat model (`gemini-2.5-flash`) |
| `GEMINI_EMBEDDING_MODEL` / `GEMINI_TIMEOUT_SECONDS` | embedding-service | Gemini embedding model (`gemini-embedding-001`) and timeout (`30`) |
| `LLM_MODEL` / `LLM_TEMPERATURE` / `LLM_TIMEOUT_SECONDS` | agent-service (and retrieval HyDE model) | Chat model (`gpt-4o-mini`), temperature (`0.7`), timeout (`30`) |
| `REINDEX_CHUNK_SIZE` | embedding-service | Reindex paging chunk size (`500`) |

**Provider selection (no cloud usage by default):**

- Embeddings: `auto` chooses OpenAI only when `OPENAI_API_ENABLED=true` and a key is set, else Ollama when `OLLAMA_ENABLED=true`, else the deterministic local provider. `EMBEDDING_PROVIDER=gemini` with `GEMINI_API_KEY` uses Gemini `embedContent` (explicit only, so setting a Gemini key for chat does not silently change embeddings). Groq has no embeddings API. The local provider hashes normalized content terms, bigrams, character trigrams, and curated concepts into a fixed-size L2-normalized vector. It is deterministic and offline, but it is lexical/feature-based rather than a neural semantic embedding.
- HyDE query rewrite: `auto` uses OpenAI when enabled+keyed, else Groq when `GROQ_API_KEY` is set, else Gemini when `GEMINI_API_KEY` is set, else Ollama when enabled, else local template/term expansion.
- Agent answers: `auto` uses OpenAI when enabled+keyed, else Groq when `GROQ_API_KEY` is set, else Gemini when `GEMINI_API_KEY` is set, else Ollama when enabled, else a deterministic grounded local answer composed from retrieved memories with `[n]` citations and memory IDs.
- If a configured remote provider fails (HTTP error, timeout, missing key), chat/HyDE fall back to the deterministic local path and embeddings fall back to local hashing.
- `POST /api/v1/embedding-models/switch` only changes the active in-memory model metadata used by the deterministic/configured provider; to use a different Ollama/OpenAI/Gemini model configure the corresponding model env vars and reindex.
- Pass API keys only through environment variables or a secret manager. Keys are never written to config files or logs in this repository; do not commit them.

Example (PowerShell) enabling Groq for chat/HyDE while keeping local embeddings:

```powershell
$env:GROQ_API_KEY = "<your-groq-key>"
$env:LLM_PROVIDER = "groq"   # or leave "auto" to pick Groq when the key is set
$env:HYDE_PROVIDER = "groq"
```

Example enabling Gemini for chat/HyDE and explicitly for embeddings (reindex after changing the embedding provider/model):

```powershell
$env:GEMINI_API_KEY = "<your-gemini-key>"
$env:LLM_PROVIDER = "gemini"
$env:HYDE_PROVIDER = "gemini"
$env:EMBEDDING_PROVIDER = "gemini"
$env:EMBEDDING_MODEL_NAME = "gemini-embedding-001"
```

## Security & Compliance

- **Accounts & sessions**: users and tenants are persisted in PostgreSQL; passwords are BCrypt-hashed; refresh tokens are random, stored hashed, single-use rotated, and revoked on reuse/logout. Admin-only user/role/tenant operations require `ROLE_ADMIN`.
- **JWT signing-key rotation**: set `JWT_SECRET` to the new secret and `JWT_KEY_ID` to a new ID; list old secrets in `JWT_PREVIOUS_SECRETS` (comma-separated, on both auth and gateway services) until existing access tokens expire. Tokens carry `kid`, `tenantId`, `userId`, and `roles`. Gateway also accepts tokens signed with previous secrets during rotation.
- **Gateway public routes**: `/auth/register`, `/auth/login`, `/auth/refresh`, `/auth/logout`, `/auth/health`, the static UI/docs assets, Swagger webjars, `/actuator*`, and `OPTIONS` are public. `/auth/me`, `/auth/users`, `/auth/tenant`, `/auth/logout-all`, and all `/api/v1/**` routes require a valid bearer token (auth-service also enforces authentication/roles on its protected endpoints).
- **Tenant isolation**: application queries are tenant-scoped and PostgreSQL RLS policies are applied to tenant tables. Gateway strips client-supplied `X-Tenant-Id`/`X-User-Id`/`X-User-Roles` headers and injects them from the validated JWT.
- **Audit logging**: `audit.event` Kafka messages are persisted to `audit_log` by compliance-service.
- **GDPR**:
  - `GET /api/v1/gdpr/export/{userId}` exports memories, versions, conflicts, and audit events.
  - `POST /api/v1/gdpr/erasure` soft-deletes the user's memories, records a compliance request, publishes audit/deletion events, and removes data from Weaviate/OpenSearch asynchronously.
  - `GET /api/v1/gdpr/erasure/{requestId}` reads request status from PostgreSQL.

> **Local-only security warning:** this repository ships development defaults (JWT secret, PostgreSQL credentials, plaintext HTTP, open self-registration, trusted direct-access headers when bypassing the gateway). It is intended for local development and trusted private networks only. Do not expose services or the gateway directly to the public internet; place any shared deployment behind an authenticated TLS reverse proxy, change `JWT_SECRET` and database credentials, restrict registration/admin access, and review RLS/downstream header trust boundaries. A registration user becomes admin of a new tenant workspace, so public signup must be disabled or gated before internet exposure.

## Current Limitations

- **Local-first AI stages**: without a configured provider, embeddings are deterministic lexical/feature hashed vectors (not neural semantic embeddings), HyDE is a local template expansion, re-ranking combines hashed-similarity and lexical features (not a cross-encoder), and the agent returns extractive grounded answers with citations rather than generated prose. Enable Ollama locally or an API-key provider (OpenAI, Groq, Gemini) for higher-quality semantic behavior; cloud providers require outbound network access and provider accounts/quotas, and their output quality/limits should be verified for your data. Groq is chat/HyDE only (no embeddings API). Gemini embeddings require `EMBEDDING_PROVIDER=gemini` and a reindex when switching embedding models/providers.
- **Local deployment shape**: `docker-compose.yml` runs infrastructure only; application services are started via Gradle/JARs. Kubernetes manifests exist but have not been deployed/tested end-to-end in a cluster.
- **Personal scale target**: suitable for a few agents (for example 4-5 agents) on one machine (16 GB RAM recommended). It is not hardened for production HA, multi-node failover, or internet-facing multi-tenant use.
- **Key rotation transport**: rotation propagates shared secrets via configuration (`JWT_PREVIOUS_SECRETS`), not a JWKS endpoint; coordinate secret changes across auth-service and gateway.
- **Reindexing scope**: `POST /api/v1/embedding-models/reindex` runs synchronously and reports the batch job status; large corpora will hold the HTTP request open for the duration of the job.

## Observability

- Health/metrics: Spring Actuator at `/actuator/health` and `/actuator/prometheus` on each service.
- Prometheus config and a Grafana dashboard are available under `k8s/`.
- Jaeger UI: `http://localhost:16686` (OTLP collector on `4317`).

## Testing

```bash
./gradlew test
./gradlew bootJar
python -m unittest discover -s sdk/python -p "test_*.py" -v
python sdk/python/example.py   # requires the local stack + infrastructure running
```

CI runs on every push to `main` (compile, tests, boot JAR build, checkstyle job, security scan, Docker build). Most Java tests are unit/mock-based; the end-to-end flow should also be smoke-tested with the infrastructure running (the Python SDK example exercises register/login, memory write -> async embedding/indexing -> retrieval -> grounded agent, pruning/summarization, GDPR, and reindex).

## Documentation

- [OpenAPI Specification](gateway/src/main/resources/static/openapi.yaml) — canonical REST API contract (also served at `/openapi.yaml` and browsable via Swagger UI).
- [Python SDK](sdk/python/README.md) — client usage, methods, and offline tests.
- [Technical Specification](PRD.md) - Functional requirements and design patterns.
- [docs/adr/](docs/adr/) - Architecture Decision Records.
- [docs/runbooks/](docs/runbooks/) - Operational guides for reindexing and compliance.

## Contributing

Please see `CLAUDE.md` for development guidelines, coding standards, and build commands.

---

© 2026 AI Memory Systems Enterprise. All rights reserved.
