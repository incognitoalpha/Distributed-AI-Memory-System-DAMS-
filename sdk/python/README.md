# DAMS Python SDK

A dependency-free Python client for the DAMS API Gateway (all endpoints are listed in
[`gateway/src/main/resources/static/openapi.yaml`](../../gateway/src/main/resources/static/openapi.yaml)).
It uses only the standard library (`urllib`), so Python 3.8+ can import it directly.

## Usage

```python
from dams_client import DamsClient

client = DamsClient("http://localhost:8080")

# Register a workspace + first admin user (or use client.login(email, password))
client.register(tenant_name="Acme Labs", email="ada@example.com", password="s3cret-pass-123")

# Create a memory; embedding + indexing happen asynchronously via Kafka
created = client.create_memory("I live in Seattle and prefer tea over coffee.")
client.wait_until_indexed(created["memoryId"])

# Hybrid retrieval (HyDE + vector/BM25 + RRF + re-ranking + token budget)
hits = client.retrieve("Where do I live?")
for hit in hits["memories"]:
    print(hit["score"], hit["content"])

# Grounded agent
print(client.converse("What do you remember about my preferences?")["response"])

# Summarize memories into a persisted SEMANTIC memory
client.summarize_memories([created["memoryId"]], prune_sources=False)

# Refresh-token rotation is automatic on 401; logout revokes the refresh token
client.logout()
```

## Behaviour

- `register` / `login` / `refresh` store `accessToken`, `refreshToken`, `user` and `tenant`.
- Protected requests send `Authorization: Bearer <accessToken>`. On a `401`, the client
  calls `/auth/refresh` once and retries; if refresh fails the error is raised.
- Refresh tokens are single-use and rotated by the server; reuse of a revoked token
  revokes all sessions for that user.
- Non-2xx responses raise `DamsApiError` with `.status`, `.error_code`, `.message` and
  `.payload`.
- The client never sends identity headers (`X-Tenant-Id`, `X-User-Id`, `X-User-Roles`);
  the gateway derives them from the validated JWT and strips client-supplied values.

## Methods

| Area | Methods |
| --- | --- |
| Auth | `register`, `login`, `refresh`, `logout(all_sessions=False)`, `me`, `get_tenant`, `update_tenant` |
| Users (admin) | `list_users`, `create_user`, `update_user_roles`, `deactivate_user` |
| Memories | `create_memory`, `list_memories`, `get_memory`, `update_memory`, `delete_memory`, `memory_versions`, `wait_until_indexed` |
| Retrieval | `retrieve(query, token_budget=2048)` |
| Agent | `converse(message, conversation_id=None)` |
| Embedding models | `current_embedding_model`, `reindex`, `switch_embedding_model` |
| GDPR | `gdpr_export`, `gdpr_erasure`, `gdpr_erasure_status` |
| Pruning | `pruning_status`, `run_pruning`, `hard_delete`, `soft_delete_memory`, `summarize_memories` |

## Example and tests

- `example.py` runs a full end-to-end smoke flow against a locally running stack.
- `test_dams_client.py` runs offline unit tests:

```bash
python -m unittest discover -s sdk/python -p "test_*.py" -v
```

## Notes

- Default local deployment uses development secrets and is **not** hardened for public
  internet exposure; see the root `README.md` security section.
- SDK calls through the gateway enforce tenant isolation via JWT claims; admin-only
  endpoints (`/auth/users`, `/auth/tenant` updates, pruning runs) require `ROLE_ADMIN`.
