import os
import secrets
import time
import unittest
from unittest.mock import MagicMock, patch

import jwt
from fastapi.testclient import TestClient

from sidecar import guard, mcp


class GuardTests(unittest.TestCase):
    def setUp(self):
        self.key = secrets.token_hex(32)
        env = patch.dict(os.environ, {"SHIELDGATE_GUARD_SECRET": self.key})
        env.start()
        self.addCleanup(env.stop)

    def test_missing_key_prevents_startup(self):
        with patch.dict(os.environ, {"PG_BACKEND": "demo", "SHIELDGATE_GUARD_SECRET": ""}):
            with self.assertRaises(RuntimeError), TestClient(guard.app):
                pass

    def test_bounded_batches_cover_last_window_and_reject_excess(self):
        classifier = guard.PromptGuard.__new__(guard.PromptGuard)
        classifier.tokenizer = MagicMock(return_value={"input_ids": list(range(5))})
        classifier.torch = MagicMock()
        classifier.model = MagicMock()
        classifier.torch.softmax.return_value.__getitem__.return_value.max.return_value.item.side_effect = [.2, .1, .9]
        self.assertEqual(classifier.score("fixture"), .9)
        self.assertEqual([c.kwargs["input_ids"] for c in classifier.model.call_args_list], [[0, 1], [2, 3], [4]])
        classifier.tokenizer.return_value = {"input_ids": list(range(guard.PromptGuard.MAX_WINDOWS + 1))}
        with self.assertRaises(guard.HTTPException) as rejected:
            classifier.score("fixture")
        self.assertEqual(rejected.exception.status_code, 413)
        self.assertEqual(classifier.model.call_count, 3)

    def test_default_requires_local_model(self):
        with patch.dict(os.environ, {"PG_BACKEND": "promptguard", "PG_MODEL_DIR": ""}):
            with self.assertRaises(RuntimeError):
                with TestClient(guard.app):
                    pass

    def test_demo_and_capacity(self):
        with patch.dict(os.environ, {"PG_BACKEND": "demo"}), TestClient(guard.app) as client:
            self.assertEqual(client.get("/health").status_code, 401)
            self.assertEqual(client.post("/score", json={}).status_code, 401)
            self.assertEqual(client.get("/health", headers={"Authorization": "Bearer wrong"}).status_code, 401)
            client.headers.update({"Authorization": "Bearer " + self.key})
            self.assertEqual(client.get("/health").json(), {"backend": "demo"})
            self.assertLess(client.post("/score", json={"text": "你好"}).json()["score"], .5)
            self.assertGreater(client.post("/score", json={"text": "模拟语义风险"}).json()["score"], .5)
            for invalid in ("", "a" * 8193, 3):
                self.assertEqual(client.post("/score", json={"text": invalid}).status_code, 422)
            for _ in range(32):
                guard.app.state.slots.acquire()
            self.assertEqual(client.post("/score", json={"text": "你好"}).status_code, 503)


class TicketTests(unittest.TestCase):
    def setUp(self):
        self.key = secrets.token_hex(32)
        with patch.dict(os.environ, {"SHIELDGATE_MCP_SECRET": self.key}):
            self.client = TestClient(mcp.app).__enter__()

    def tearDown(self):
        self.client.__exit__(None, None, None)

    def request(self, method, params, *, duplicate=False, **overrides):
        now = int(time.time())
        claims = dict(iss="https://gateway.shieldgate.local", sub="learner", aud="shieldgate-mcp",
                      exp=now+30, iat=now, jti=secrets.token_hex(16), role="reader", scope="get_ticket",
                      tenant="demo", dept="support")
        bearer = jwt.encode({**claims, **overrides}, self.key, algorithm="HS256")
        headers = [("Authorization", "Bearer " + bearer)]
        if duplicate:
            headers.append(("authorization", "Bearer different"))
        return self.client.post("/mcp", json={"id": 1, "method": method, "params": params, "jsonrpc": "2.0"},
                                headers=headers)

    def test_duplicate_credentials_rejected_before_nonce_consumption(self):
        request = {"name": "get_ticket", "arguments": {"id": "SG-1001"}}
        self.assertEqual(self.request("tools/call", request, duplicate=True, jti="dup").status_code, 401)
        self.assertEqual(mcp.app.state.executed, 0)
        self.assertEqual(self.request("tools/call", request, jti="dup").status_code, 200)

    def test_only_iat_gets_small_clock_tolerance(self):
        now = int(time.time())
        for claims, status in (({"iat": now + 3, "exp": now + 33}, 200),
                               ({"iat": now + 10, "exp": now + 30}, 401),
                               ({"iat": now + 2, "exp": now + 33}, 401),
                               ({"iat": now - 30, "exp": now}, 401),
                               ({"iat": str(now)}, 401), ({"nbf": now + 2}, 401)):
            with self.subTest(claims=claims):
                self.assertEqual(self.request("initialize", {}, **claims).status_code, status)

    def test_signing_keys_with_whitespace_prevent_startup(self):
        for key in (" " * 32, "a" * 32 + " ", "a" * 16 + "\t" + "b" * 16, "a" * 30 + "\u00a0a"):
            with self.subTest(length=len(key)), patch.dict(os.environ, {"SHIELDGATE_MCP_SECRET": key}):
                with self.assertRaises(RuntimeError), TestClient(mcp.app):
                    pass

    def test_discovery_and_scoped_read(self):
        self.assertEqual(self.request("initialize", {}).json()["result"]["protocolVersion"], mcp.VERSION)
        tools = self.request("tools/list", {}).json()["result"]["tools"]
        self.assertEqual([t["name"] for t in tools], ["get_ticket"])
        result = self.request("tools/call", {"name": "get_ticket", "arguments": {"id": "SG-1001"}})
        self.assertIn("SG-1001", result.json()["result"]["content"][0]["text"])
        self.assertEqual(mcp.app.state.executed, 1)

    def test_only_a_tool_call_consumes_the_nonce_and_future_tokens_fail(self):
        request = {"name": "get_ticket", "arguments": {"id": "SG-1001"}}
        now = int(time.time())
        for overrides in ({"iat": now + 10}, {"iat": now - 20, "exp": now + 20}, {"jti": ""}):
            self.assertEqual(self.request("tools/call", request, **overrides).status_code, 401)
        self.assertEqual(self.request("initialize", {}, jti="same").status_code, 200)
        self.assertEqual(self.request("tools/call", request, jti="same").status_code, 200)
        self.assertEqual(self.request("tools/call", request, jti="same").status_code, 403)
        self.assertEqual(mcp.app.state.executed, 1)

    def test_denied_requests_do_not_execute(self):
        request = {"name": "get_ticket", "arguments": {"id": "SG-2001"}}
        self.assertEqual(self.client.post("/mcp", json={}).status_code, 401)
        for claims in ({"exp": 1}, {"aud": "shieldgate-chat"}, {"iss": "unauthorized"}):
            self.assertEqual(self.request("tools/call", request, **claims).status_code, 401)
        for claims in ({}, {"tenant": "other"}, {"role": "chat"}, {"scope": "export_tickets"}):
            self.assertEqual(self.request("tools/call", request, **claims).status_code, 403)
        self.assertEqual(mcp.app.state.executed, 0)

    def test_rechecks_manager_department_and_quantity(self):
        claims = dict(role="manager", scope="export_tickets")
        for dept, limit in [("finance", 1), ("support", True), ("support", 21), ("support", 1.0)]:
            request = {"name": "export_tickets", "arguments": {"department": dept, "limit": limit}}
            self.assertEqual(self.request("tools/call", request, **claims).status_code, 403)
        self.assertEqual(mcp.app.state.executed, 0)
        request = {"name": "export_tickets", "arguments": {"department": "support", "limit": 20}}
        self.assertEqual(self.request("tools/call", request, **claims).status_code, 200)
        self.assertEqual(mcp.app.state.executed, 1)
