"""Zero-dependency Python client for the DAMS (Distributed AI Memory System) API.

Only the Python standard library is used (``urllib``), so the SDK works in any
Python 3.8+ environment with no installation step.

Quick start::

    from dams_client import DamsClient

    client = DamsClient("http://localhost:8080")
    client.register(tenant_name="Acme Labs", email="ada@example.com", password="s3cret-pass")
    client.create_memory("I live in Seattle and prefer tea over coffee.")
    result = client.retrieve("Where do I live?")
    print(result["memories"])

The client stores access/refresh tokens in memory and automatically rotates the
refresh token once when a protected request returns HTTP 401. Refresh tokens are
single-use: every refresh returns a new pair, which the client saves.
"""

from __future__ import annotations

import json
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any, Dict, Iterable, List, Optional


class DamsApiError(Exception):
    """Raised when the DAMS gateway returns a non-2xx response."""

    def __init__(self, status: int, message: str, error_code: Optional[str] = None,
                 payload: Any = None):
        super().__init__(f"DAMS API error {status}: {message}")
        self.status = status
        self.error_code = error_code
        self.message = message
        self.payload = payload


class DamsClient:
    """Synchronous client for the DAMS API Gateway."""

    PUBLIC_AUTH_PATHS = frozenset({
        "/auth/register", "/auth/login", "/auth/refresh", "/auth/logout", "/auth/health",
    })

    def __init__(self, base_url: str = "http://localhost:8080", timeout: float = 30.0,
                 access_token: Optional[str] = None, refresh_token: Optional[str] = None):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.access_token: Optional[str] = access_token
        self.refresh_token: Optional[str] = refresh_token
        self.user: Optional[Dict[str, Any]] = None
        self.tenant: Optional[Dict[str, Any]] = None

    # ------------------------------------------------------------------ HTTP core

    def _request(self, method: str, path: str, body: Any = None, *, auth: bool = True,
                 retry: bool = True, raw: bool = False, headers: Optional[Dict[str, str]] = None
                 ) -> Any:
        url = self.base_url + path
        request_headers = {"Accept": "application/json"}
        if headers:
            request_headers.update(headers)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            request_headers["Content-Type"] = "application/json"
        if auth and self.access_token:
            request_headers["Authorization"] = f"Bearer {self.access_token}"

        request = urllib.request.Request(url, data=data, headers=request_headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                raw_body = response.read()
                status = response.status
        except urllib.error.HTTPError as err:
            raw_body = err.read()
            status = err.code
            err.close()
            if status == 401 and auth and retry and self.refresh_token \
                    and path.split("?")[0] not in self.PUBLIC_AUTH_PATHS:
                self.refresh()
                return self._request(method, path, body, auth=auth, retry=False, raw=raw,
                                     headers=headers)
            payload = self._parse_body(raw_body)
            message = self._extract_message(payload, err.reason)
            error_code = payload.get("errorCode") if isinstance(payload, dict) else None
            raise DamsApiError(status, message, error_code, payload) from None
        except urllib.error.URLError as err:
            raise DamsApiError(0, f"Cannot reach gateway at {self.base_url}: {err.reason}") from err

        if raw:
            return raw_body.decode("utf-8") if raw_body else None
        if not raw_body:
            return None
        return self._parse_body(raw_body)

    @staticmethod
    def _parse_body(raw_body: bytes) -> Any:
        if not raw_body:
            return None
        text = raw_body.decode("utf-8", errors="replace")
        try:
            return json.loads(text)
        except json.JSONDecodeError:
            return text

    @staticmethod
    def _extract_message(payload: Any, fallback: Any) -> str:
        if isinstance(payload, dict):
            for key in ("message", "error", "detail"):
                value = payload.get(key)
                if value:
                    return str(value)
        if isinstance(payload, str) and payload.strip():
            return payload.strip()
        return str(fallback or "Request failed")

    def _save_auth(self, data: Dict[str, Any]) -> Dict[str, Any]:
        if data:
            if data.get("accessToken"):
                self.access_token = data["accessToken"]
            if data.get("refreshToken"):
                self.refresh_token = data["refreshToken"]
            if data.get("user"):
                self.user = data["user"]
            if data.get("tenant"):
                self.tenant = data["tenant"]
        return data

    # ------------------------------------------------------------------ auth

    def register(self, tenant_name: str, email: str, password: str,
                 display_name: Optional[str] = None) -> Dict[str, Any]:
        """Create a new tenant workspace and its first admin user, then store tokens."""
        payload: Dict[str, Any] = {
            "tenantName": tenant_name, "email": email, "password": password,
        }
        if display_name:
            payload["displayName"] = display_name
        data = self._request("POST", "/auth/register", payload, auth=False)
        return self._save_auth(data)

    def login(self, email: str, password: str) -> Dict[str, Any]:
        """Authenticate with email/password and store the issued token pair."""
        data = self._request("POST", "/auth/login",
                             {"email": email, "password": password}, auth=False)
        return self._save_auth(data)

    def refresh(self) -> Dict[str, Any]:
        """Rotate the stored refresh token and store the new token pair."""
        if not self.refresh_token:
            raise DamsApiError(401, "No refresh token available; sign in first",
                               "NO_REFRESH_TOKEN")
        data = self._request("POST", "/auth/refresh",
                             {"refreshToken": self.refresh_token}, auth=False)
        return self._save_auth(data)

    def logout(self, all_sessions: bool = False) -> None:
        """Revoke the stored refresh token (or all sessions) and clear local tokens."""
        if all_sessions:
            self._request("POST", "/auth/logout-all", auth=True)
        elif self.refresh_token:
            try:
                self._request("POST", "/auth/logout",
                              {"refreshToken": self.refresh_token}, auth=False)
            except DamsApiError:
                pass  # logout is idempotent
        self.access_token = None
        self.refresh_token = None
        self.user = None
        self.tenant = None

    def me(self) -> Dict[str, Any]:
        """Return the authenticated user profile including tenant details."""
        data = self._request("GET", "/auth/me")
        if isinstance(data, dict):
            self.user = {k: v for k, v in data.items() if k != "tenant"}
            if data.get("tenant"):
                self.tenant = data["tenant"]
        return data

    def get_tenant(self) -> Dict[str, Any]:
        return self._request("GET", "/auth/tenant")

    def update_tenant(self, name: str) -> Dict[str, Any]:
        """Rename the current tenant (requires ROLE_ADMIN)."""
        return self._request("PUT", "/auth/tenant", {"name": name})

    def list_users(self) -> List[Dict[str, Any]]:
        """List users in the current tenant (requires ROLE_ADMIN)."""
        return self._request("GET", "/auth/users")

    def create_user(self, email: str, password: str, display_name: Optional[str] = None,
                    roles: Optional[Iterable[str]] = None) -> Dict[str, Any]:
        """Create a user in the current tenant (requires ROLE_ADMIN)."""
        payload: Dict[str, Any] = {"email": email, "password": password}
        if display_name:
            payload["displayName"] = display_name
        if roles:
            payload["roles"] = list(roles)
        return self._request("POST", "/auth/users", payload)

    def update_user_roles(self, user_id: str, roles: Iterable[str]) -> Dict[str, Any]:
        path = "/auth/users/" + urllib.parse.quote(str(user_id), safe="") + "/roles"
        return self._request("PUT", path, {"roles": list(roles)})

    def deactivate_user(self, user_id: str) -> None:
        path = "/auth/users/" + urllib.parse.quote(str(user_id), safe="")
        self._request("DELETE", path)

    # ------------------------------------------------------------------ memories

    def create_memory(self, content: str, memory_type: str = "EPISODIC",
                      source_conversation_id: Optional[str] = None,
                      source_session_id: Optional[str] = None) -> Dict[str, Any]:
        """Create a memory. ``sourceConversationId``/``sourceSessionId`` default to a new UUID."""
        conversation_id = source_conversation_id or str(uuid.uuid4())
        session_id = source_session_id or conversation_id
        return self._request("POST", "/api/v1/memories", {
            "content": content,
            "memoryType": memory_type,
            "sourceConversationId": conversation_id,
            "sourceSessionId": session_id,
        })

    def list_memories(self, limit: int = 50) -> List[Dict[str, Any]]:
        return self._request("GET", f"/api/v1/memories?limit={int(limit)}")

    def get_memory(self, memory_id: str) -> Dict[str, Any]:
        return self._request("GET", "/api/v1/memories/" + urllib.parse.quote(str(memory_id), safe=""))

    def update_memory(self, memory_id: str, content: str) -> Dict[str, Any]:
        """Update memory content, creating a new version."""
        return self._request("PUT", "/api/v1/memories/" + urllib.parse.quote(str(memory_id), safe=""),
                             {"content": content})

    def delete_memory(self, memory_id: str) -> None:
        self._request("DELETE", "/api/v1/memories/" + urllib.parse.quote(str(memory_id), safe=""))

    def memory_versions(self, memory_id: str) -> List[Dict[str, Any]]:
        path = "/api/v1/memories/" + urllib.parse.quote(str(memory_id), safe="") + "/versions"
        return self._request("GET", path)

    # ------------------------------------------------------------------ retrieval & agent

    def retrieve(self, query: str, token_budget: int = 2048) -> Dict[str, Any]:
        """Run hybrid retrieval (HyDE + vector/BM25 + RRF + re-ranking + budget)."""
        return self._request("POST", "/api/v1/retrieval",
                             {"query": query, "tokenBudget": int(token_budget)})

    def converse(self, message: str, conversation_id: Optional[str] = None) -> Dict[str, Any]:
        """Send a message to the memory-grounded agent."""
        payload: Dict[str, Any] = {"message": message}
        if conversation_id:
            payload["conversationId"] = conversation_id
        return self._request("POST", "/api/v1/agent/converse", payload)

    # ------------------------------------------------------------------ embedding models

    def current_embedding_model(self) -> Dict[str, Any]:
        return self._request("GET", "/api/v1/embedding-models/current")

    def reindex(self) -> Dict[str, Any]:
        """Run the batch reindex job synchronously."""
        return self._request("POST", "/api/v1/embedding-models/reindex")

    def switch_embedding_model(self, model_name: str, model_version: str,
                               dimension: int) -> Dict[str, Any]:
        """Switch the active embedding model and publish ``reindex.triggered``."""
        return self._request("POST", "/api/v1/embedding-models/switch", {
            "modelName": model_name, "modelVersion": model_version, "dimension": int(dimension),
        })

    # ------------------------------------------------------------------ GDPR

    def gdpr_export(self, user_id: Optional[str] = None) -> Any:
        target = user_id or (self.user or {}).get("userId")
        if not target:
            raise ValueError("user_id is required when no user is signed in")
        return self._request("GET", "/api/v1/gdpr/export/" + urllib.parse.quote(str(target), safe=""))

    def gdpr_erasure(self, user_id: Optional[str] = None) -> Dict[str, Any]:
        target = user_id or (self.user or {}).get("userId")
        if not target:
            raise ValueError("user_id is required when no user is signed in")
        return self._request("POST", "/api/v1/gdpr/erasure", {"userId": target})

    def gdpr_erasure_status(self, request_id: str) -> Dict[str, Any]:
        return self._request(
            "GET", "/api/v1/gdpr/erasure/" + urllib.parse.quote(str(request_id), safe=""))

    # ------------------------------------------------------------------ pruning

    def pruning_status(self) -> Dict[str, Any]:
        return self._request("GET", "/api/v1/pruning/status")

    def run_pruning(self) -> Dict[str, Any]:
        """Run pruning for the caller's tenant (requires ROLE_ADMIN)."""
        return self._request("POST", "/api/v1/pruning/run")

    def hard_delete(self) -> Dict[str, Any]:
        """Permanently delete soft-deleted memories whose hold elapsed (ROLE_ADMIN)."""
        return self._request("POST", "/api/v1/pruning/hard-delete")

    def soft_delete_memory(self, memory_id: str) -> Dict[str, Any]:
        path = "/api/v1/pruning/memories/" + urllib.parse.quote(str(memory_id), safe="") + "/soft-delete"
        return self._request("POST", path)

    def summarize_memories(self, memory_ids: Iterable[str],
                           source_conversation_id: Optional[str] = None,
                           user_id: Optional[str] = None,
                           prune_sources: bool = False) -> Dict[str, Any]:
        """Summarize memories into a persisted SEMANTIC memory."""
        payload: Dict[str, Any] = {
            "memoryIds": list(memory_ids),
            "pruneSources": bool(prune_sources),
        }
        if source_conversation_id:
            payload["sourceConversationId"] = source_conversation_id
        if user_id:
            payload["userId"] = user_id
        return self._request("POST", "/api/v1/pruning/summarize", payload)

    # ------------------------------------------------------------------ convenience

    def wait_until_indexed(self, memory_id: str, timeout: float = 15.0,
                           poll_interval: float = 0.5, expected_model_version: Optional[str] = None
                           ) -> Dict[str, Any]:
        """Poll a memory until the async embedding pipeline stamps its model version."""
        deadline = time.time() + timeout
        last = None
        while time.time() < deadline:
            last = self.get_memory(memory_id)
            version = last.get("embeddingModelVersion") if isinstance(last, dict) else None
            if version and (expected_model_version is None
                            or version == expected_model_version):
                return last
            time.sleep(poll_interval)
        return last


__all__ = ["DamsClient", "DamsApiError"]
