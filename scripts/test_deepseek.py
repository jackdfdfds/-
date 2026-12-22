"""Offline checks only. No provider account, running Redis, built JAR or network required."""
import contextlib
import getpass
import io
import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import httpx

from scripts import deepseek, lab


class LaunchTest(unittest.TestCase):
    @patch.dict(os.environ, {"DEEPSEEK_API_KEY": ""})
    def test_missing_key_never_consumes_piped_input_or_echoes_to_screen(self):
        with patch.object(sys.stdin, "isatty", return_value=False), patch.object(getpass, "getpass") as prompt:
            with self.assertRaises(SystemExit):
                deepseek.provider_key()
            prompt.assert_not_called()
        with patch.object(sys.stdin, "isatty", return_value=True), patch.object(getpass, "getpass") as prompt:
            prompt.return_value = " fixture "
            self.assertEqual(deepseek.provider_key(), "fixture")
            prompt.side_effect = getpass.GetPassWarning()
            with self.assertRaises(SystemExit):
                deepseek.provider_key()

    def test_no_dataset_replay_or_accidental_paid_mode(self):
        with patch.object(lab, "Lab") as launch, contextlib.redirect_stderr(io.StringIO()):
            for args in (["deepseek", "--dataset", "example.jsonl"], ["demo", "--smoke-test"],
                         ["bench", "--deepseek-model", "deepseek-flash"], ["evaluate", "--smoke-test"],
                         ["verify", "--deepseek-model", "deepseek-flash"]):
                with self.subTest(args=args), patch.object(sys, "argv", ["lab", *args]), self.assertRaises(SystemExit):
                    lab.main()
            launch.assert_not_called()

    def test_default_and_smoke_mode_expose_no_tools(self):
        with patch.object(lab, "Lab") as launch, patch.object(deepseek, "run"):
            for flags in ([], ["--smoke-test", "--role", "manager"]):
                with patch.object(sys, "argv", ["lab", "deepseek", *flags]):
                    lab.main()
                args = launch.call_args.args[0]
                self.assertEqual((args.role, args.deepseek_model), ("chat", "deepseek-flash"))

    @patch.dict(os.environ, {"DEEPSEEK_API_KEY": "fixture", "SHIELDGATE_PROVIDER": "deepseek"})
    def test_only_live_gateway_receives_key_and_live_mode_never_starts_mock(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(lab, "ROOT", Path(tmp)), \
                patch.object(lab.redis, "Redis"), patch.object(lab, "free_port", return_value=12345), \
                patch.object(lab.Lab, "ready"), patch.object(lab.subprocess, "Popen") as start, \
                contextlib.redirect_stdout(io.StringIO()):
            for module in ("mock-upstream", "shieldgate-gateway"):
                folder = Path(tmp) / module / "target"
                folder.mkdir(parents=True)
                (folder / f"{module}.jar").touch()
            for mode, role, count in (("demo", "reader", 4), ("deepseek", "reader", 3), ("deepseek", "chat", 2)):
                start.reset_mock()
                args = SimpleNamespace(mode=mode, role=role, redis_port=16379, backend="demo",
                                       deepseek_model="deepseek-flash", delay_ms=10)
                with self.subTest(mode=mode, role=role), contextlib.closing(lab.Lab(args)) as instance:
                    instance.launch()
                    self.assertEqual(start.call_count, count)
                    for call in start.call_args_list:
                        command = " ".join(call.args[0])
                        env = call.kwargs["env"]
                        self.assertNotIn("fixture", command)
                        if mode == "deepseek":
                            self.assertNotIn("mock-upstream", command)
                        if mode == "deepseek" and "shieldgate-gateway" in command:
                            self.assertEqual(env["DEEPSEEK_API_KEY"], "fixture")
                            self.assertEqual(env["SHIELDGATE_PROVIDER"], "deepseek")
                            self.assertEqual(env["SHIELDGATE_LAB_ENABLED"], "false")
                            self.assertNotIn("SHIELDGATE_MODEL_URL", env)
                            self.assertNotIn("SHIELDGATE_TPM", env)
                        else:
                            self.assertNotIn("DEEPSEEK_API_KEY", env)
                            self.assertNotIn("SHIELDGATE_PROVIDER", env)


class StreamTest(unittest.TestCase):
    TEXT = 'data: {"choices":[{"delta":{"content":"你好"}}]}\n\n'
    FINISH = 'data: {"choices":[{"delta":{},"finish_reason":"stop"}]}\n\n'
    USAGE = 'data: {"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}\n\n'
    DONE = 'data: [DONE]\n\n'

    def deliver(self, data, status=200, content_type="text/event-stream"):
        def respond(request):
            self.assertEqual(str(request.url), "http://127.0.0.1:12345/v1/chat/completions")
            self.assertEqual(json.loads(request.content), lab.payload("hello", max_tokens=64))
            return httpx.Response(status, text=data, headers={"Content-Type": content_type})

        with httpx.Client(transport=httpx.MockTransport(respond)) as client, \
                contextlib.redirect_stdout(io.StringIO()) as output:
            instance = SimpleNamespace(client=client, url="http://127.0.0.1:12345", headers=Mock(return_value={}),
                                       args=SimpleNamespace(smoke_test=True, role="chat"))
            passed = deepseek.stream_once(instance, "hello")
            instance.headers.assert_called_once_with(role="chat")
            return passed, output.getvalue()

    def test_smoke_requires_full_stream_and_valid_accounting(self):
        frames = [self.TEXT, self.FINISH, self.USAGE, self.DONE]
        passed, output = self.deliver("".join(frames))
        self.assertTrue(passed)
        self.assertIn("你好", output)
        self.assertIn("[DONE] finish=stop chunks=1 input=3 output=2 total=5", output)
        for frame in frames:
            with self.subTest(missing=frame):
                self.assertFalse(self.deliver("".join(frames).replace(frame, ""))[0])
        self.assertFalse(self.deliver("".join(frames).replace('"total_tokens":5', '"total_tokens":6'))[0])

    def test_provider_error_has_safe_hint_and_fails_smoke(self):
        passed, output = self.deliver('data: {"error":{"code":"model_insufficient_balance"}}\n\n', 502)
        self.assertFalse(passed)
        self.assertIn("余额不足", output)
        self.assertNotIn("[DONE]", output)

    def test_pre_stream_json_error_uses_safe_hint_without_printing_provider_message(self):
        data = json.dumps({"error": {"code": "model_insufficient_balance", "type": "server_error",
                                     "message": "private provider details"}})
        passed, output = self.deliver(data, 502, "application/json; charset=utf-8")
        self.assertFalse(passed)
        self.assertIn("余额不足", output)
        self.assertNotIn("private provider details", output)
        self.assertNotIn("[DONE]", output)
