"""Offline unit tests for the zero-dependency DAMS Python SDK.

A tiny local HTTP server stubs the gateway so no Docker stack is required.
Run with:

    python -m unittest discover -s sdk/python -p "test_*.py" -v
"""

from __future__ import annotations

import json
import os
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, os.path.dirname(__file__))

from dams_client import DamsApiError, DamsClient  # noqa: E402


class StubGateway:
    """Stateful stub implementing the small subset of gateway behaviour under test."""

    def __init__(self):
        self.requests = []
        self.tokens_issued = 0
        self.refresh_rotations = 1
        self.memories = {}
        self.fail_next_401 = False
        self.validate_tokens = {}
        self.expired_access_tokens = set()

    def issue(self):
        self.tokens_issued += 1
        access = f"access-{self.tokens_issued}"
        refresh = f"refresh-{self.tokens_issued}"
        self.validate_tokens[access] = refresh
        return {
            "accessToken": access,
            "refreshToken": refresh,
            "tokenType": "Bearer",
            "expiresIn": 3600,
            "issuedAt": "2026-01-01T00:00:00Z",
            "user": {
                "userId": "11111111-1111-1111-1111-111111111111",
                "tenantId": "22222222-2222-2222-2222-222222222222",
                "email": "ada@example.com",
                "displayName": "Ada",
                "roles": ["ROLE_USER", "ROLE_ADMIN"],
                "active": True,
            },
            "tenant": {
                "tenantId": "22222222-2222-2222-2222-222222222222",
                "name": "Acme Labs",
                "slug": "acme-labs",
            },
        }


def make_handler(state: StubGateway):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002 - silence test output
            pass

        def _send(self, status, body=None):
            self.send_response(status)
            if body is None:
                self.end_headers()
                return
            raw = json.dumps(body).encode("utf-8")
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _body(self):
            length = int(self.headers.get("Content-Length") or 0)
            if length == 0:
                return None
            return json.loads(self.rfile.read(length).decode("utf-8"))

        def _authed_user(self):
            header = self.headers.get("Authorization", "")
            if not header.startswith("Bearer "):
                return None
            token = header[len("Bearer "):]
            if token in state.expired_access_tokens:
                return None
            return state.validate_tokens.get(token)

        def do_POST(self):  # noqa: N802
            body = self._body()
            state.requests.append(("POST", self.path, body))
            if self.path == "/auth/register":
                return self._send(201, state.issue())
            if self.path == "/auth/login":
                if body and body.get("password") == "wrong":
                    return self._send(401, {"errorCode": "INVALID_CREDENTIALS",
                                            "message": "Invalid email or password"})
                return self._send(200, state.issue())
            if self.path == "/auth/refresh":
                if body and body.get("refreshToken") in state.validate_tokens.values():
                    return self._send(200, state.issue())
                return self._send(401, {"errorCode": "INVALID_REFRESH_TOKEN",
                                        "message": "Refresh token is invalid or expired"})
            if self.path.startswith("/api/v1/memories"):
                if not self._authed_user():
                    return self._send(401, {"message": "Missing or invalid token"})
                memory_id = f"33333333-3333-3333-3333-{len(state.memories) + 1:012d}"
                memory = {
                    "memoryId": memory_id,
                    "content": body["content"],
                    "memoryType": body["memoryType"],
                    "version": 1,
                    "embeddingModelVersion": "text-embedding-3-small-v1",
                    "embeddingDimension": 1536,
                    "importanceScore": 0.5,
                }
                state.memories[memory_id] = memory
                return self._send(201, memory)
            if self.path == "/api/v1/retrieval":
                if not self._authed_user():
                    return self._send(401, {"message": "Missing or invalid token"})
                return self._send(200, {"memories": list(state.memories.values()),
                                        "count": len(state.memories), "tokenBudget": 2048})
            if self.path == "/api/v1/pruning/summarize":
                if not self._authed_user():
                    return self._send(401, {"message": "Missing or invalid token"})
                return self._send(200, {
                    "memoryId": "44444444-4444-4444-4444-444444444444",
                    "summary": "Summary of memories",
                    "sourceMemoryCount": len(body["memoryIds"]),
                    "prunedSourceCount": 0,
                })
            return self._send(404, {"message": "not found"})

        def do_GET(self):  # noqa: N802
            state.requests.append(("GET", self.path, None))
            path = self.path.split("?")[0]
            if path == "/auth/me":
                if not self._authed_user():
                    return self._send(401, {"errorCode": "UNAUTHORIZED",
                                            "message": "Authentication is required"})
                data = state.issue()
                me = dict(data["user"])
                me["tenant"] = data["tenant"]
                return self._send(200, me)
            if path == "/api/v1/memories":
                if not self._authed_user():
                    return self._send(401, {"message": "Missing or invalid token"})
                return self._send(200, list(state.memories.values()))
            if path.startswith("/api/v1/memories/"):
                if not self._authed_user():
                    return self._send(401, {"message": "Missing or invalid token"})
                memory_id = path.rsplit("/", 1)[-1]
                if memory_id in state.memories:
                    return self._send(200, state.memories[memory_id])
                return self._send(404, {"message": "Memory not found"})
            if path == "/api/v1/embedding-models/current":
                if not self._authed_user():
                    return self._send(401, {"message": "Missing or invalid token"})
                return self._send(200, {"modelName": "text-embedding-3-small",
                                        "modelVersion": "v1",
                                        "fullVersion": "text-embedding-3-small-v1",
                                        "dimension": 1536, "isActive": True})
            return self._send(404, {"message": "not found"})

        def do_DELETE(self):  # noqa: N802
            state.requests.append(("DELETE", self.path, None))
            if not self._authed_user():
                return self._send(401, {"message": "Missing or invalid token"})
            if self.path.startswith("/api/v1/memories/"):
                memory_id = self.path.rsplit("/", 1)[-1]
                state.memories.pop(memory_id, None)
                return self._send(204)
            return self._send(404, {"message": "not found"})

    return Handler


class DamsClientTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.state = StubGateway()
        cls.server = HTTPServer(("127.0.0.1", 0), make_handler(cls.state))
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.base_url = f"http://127.0.0.1:{cls.port}"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        self.state.requests.clear()
        self.client = DamsClient(self.base_url, timeout=5)

    def test_register_stores_tokens_and_me_loads_profile(self):
        auth = self.client.register("Acme Labs", "ada@example.com", "s3cret-pass")
        self.assertEqual(auth["tokenType"], "Bearer")
        self.assertIsNotNone(self.client.access_token)
        self.assertIsNotNone(self.client.refresh_token)
        self.assertEqual(self.client.user["email"], "ada@example.com")
        self.assertEqual(self.client.tenant["slug"], "acme-labs")

        me = self.client.me()
        self.assertEqual(me["userId"], self.client.user["userId"])
        self.assertEqual(me["tenant"]["name"], "Acme Labs")

    def test_login_failure_raises_typed_error(self):
        with self.assertRaises(DamsApiError) as ctx:
            self.client.login("ada@example.com", "wrong")
        self.assertEqual(ctx.exception.status, 401)
        self.assertEqual(ctx.exception.error_code, "INVALID_CREDENTIALS")

    def test_protected_request_without_token_returns_401_error(self):
        with self.assertRaises(DamsApiError) as ctx:
            self.client.list_memories()
        self.assertEqual(ctx.exception.status, 401)

    def test_expired_access_token_triggers_refresh_and_retry(self):
        self.client.register("Acme Labs", "ada@example.com", "s3cret-pass")
        old_refresh = self.client.refresh_token
        first_access = self.client.access_token
        # Invalidate the access token server-side while keeping the refresh token valid.
        self.state.expired_access_tokens.add(first_access)

        memories = self.client.list_memories()
        self.assertIsInstance(memories, list)
        self.assertNotEqual(self.client.access_token, first_access)
        self.assertNotEqual(self.client.refresh_token, old_refresh)
        self.assertEqual([r[1] for r in self.state.requests].count("/auth/refresh"), 1)

    def test_memory_crud_and_retrieval_round_trip(self):
        self.client.register("Acme Labs", "ada@example.com", "s3cret-pass")
        created = self.client.create_memory("I live in Seattle and prefer tea.")
        memory_id = created["memoryId"]
        self.assertEqual(created["memoryType"], "EPISODIC")
        body = [r[2] for r in self.state.requests if r[1] == "/api/v1/memories"][0]
        self.assertEqual(body["sourceConversationId"], body["sourceSessionId"])

        fetched = self.client.get_memory(memory_id)
        self.assertEqual(fetched["content"], "I live in Seattle and prefer tea.")
        waited = self.client.wait_until_indexed(memory_id, timeout=2.0, poll_interval=0.05)
        self.assertEqual(waited["embeddingModelVersion"], "text-embedding-3-small-v1")

        result = self.client.retrieve("Where do I live?")
        self.assertEqual(result["count"], 1)
        self.assertEqual(result["memories"][0]["memoryId"], memory_id)

        self.client.delete_memory(memory_id)
        with self.assertRaises(DamsApiError):
            self.client.get_memory(memory_id)

    def test_summarize_and_logout(self):
        self.client.register("Acme Labs", "ada@example.com", "s3cret-pass")
        result = self.client.summarize_memories(
            ["33333333-3333-3333-3333-000000000001"], prune_sources=True)
        self.assertEqual(result["sourceMemoryCount"], 1)
        body = [r[2] for r in self.state.requests if r[1] == "/api/v1/pruning/summarize"][0]
        self.assertTrue(body["pruneSources"])
        self.assertNotIn("userId", body)

        self.client.logout()
        self.assertIsNone(self.client.access_token)
        self.assertIsNone(self.client.refresh_token)
        logout_call = [r for r in self.state.requests if r[1] == "/auth/logout"]
        self.assertEqual(len(logout_call), 1)


if __name__ == "__main__":
    unittest.main()
