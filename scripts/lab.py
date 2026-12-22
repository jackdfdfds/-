"""Run from the project root: python -m scripts.lab demo --redis-port 16379."""
import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import time

import httpx
import jwt
import redis

ROOT = Path(__file__).resolve().parents[1]
HOST = "127.0.0.1"


def free_port():
    with socket.socket() as sock:
        sock.bind((HOST, 0))
        return sock.getsockname()[1]


def payload(text, **options):
    return {"stream": True, "messages": [{"role": "user", "content": text}], **options}


def events(response):
    if response.headers.get("content-type", "").startswith("application/json"):
        response.read()
        yield response.json()
        return
    for line in response.iter_lines():
        if line.startswith("data:"):
            value = line[5:].strip()
            if not value:
                continue
            yield value if value == "[DONE]" else json.loads(value)


def content(frame):
    if isinstance(frame, dict) and frame.get("choices"):
        return frame["choices"][0]["delta"].get("content", "")
    return ""


class Lab:
    """Only starts and stops its own loopback children. Redis is external."""

    def __init__(self, args):
        self.args = args
        self.live = args.mode == "deepseek"
        self.client = httpx.Client(timeout=130 if self.live else 30, trust_env=False)
        self.redis = redis.Redis(host=HOST, port=args.redis_port, password=os.getenv("SPRING_DATA_REDIS_PASSWORD"),
                                 decode_responses=True, socket_connect_timeout=2, socket_timeout=3)
        self.children = {}
        self.secret = secrets.token_hex(32)
        self.mcp_secret = secrets.token_hex(32)
        self.guard_secret = secrets.token_hex(32)
        self.run_id = "lab-" + secrets.token_hex(8)
        self.model = args.deepseek_model if self.live else self.run_id
        self.directory = ROOT / ".local" / self.run_id
        self.directory.mkdir(parents=True)
        self.ports = {}

    def start(self, name, command, **variables):
        port = self.ports.setdefault(name, free_port())
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith(
            ("SPRING_", "SHIELDGATE_", "PG_", "SERVER_", "MANAGEMENT_", "SG_TEST_", "DEEPSEEK_"))}
        env.update({k: str(v) for k, v in variables.items()})
        args = [str(arg).replace("{port}", str(port)) for arg in command]
        with (self.directory / f"{name}.log").open("ab") as out:
            self.children[name] = subprocess.Popen(
                args, cwd=ROOT, env=env, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        return f"http://{HOST}:{port}"

    def python(self, service, **env):
        return self.start(service, [sys.executable, "-m", "uvicorn", f"sidecar.{service}:app",
                                    "--host", HOST, "--port", "{port}", "--no-access-log"], **env)

    def java(self, name, module, **env):
        # Windows locks running JARs. All processes in this run use a private snapshot.
        jar = self.directory / f"{module}.jar"
        if not jar.exists():
            build = ROOT / module / "target" / jar.name
            if not build.is_file():
                raise RuntimeError("Build this version with JDK 21 first (remove -SkipBuild)")
            shutil.copyfile(build, jar)
        java = Path(os.environ["JAVA_HOME"]) / "bin" / "java" if "JAVA_HOME" in os.environ else "java"
        return self.start(name, [java, "-Xmx384m", "-jar", jar, "--server.port={port}",
                                 "--server.address=127.0.0.1"], **env)

    def start_guard(self):
        self.guard = self.python("guard", PG_BACKEND=self.args.backend, PG_MODEL_DIR=os.getenv("PG_MODEL_DIR", ""),
                                 SHIELDGATE_GUARD_SECRET=self.guard_secret)

    def start_gateway(self, name="gateway", **extra):
        env = dict(SHIELDGATE_GUARD_URL=self.guard, SHIELDGATE_GUARD_BACKEND=self.args.backend,
                   SHIELDGATE_GUARD_SECRET=self.guard_secret,
                   SHIELDGATE_GUARD_TIMEOUT_MS=5000 if self.args.backend == "promptguard" else 1200,
                   SHIELDGATE_MODEL=self.model, SHIELDGATE_JWT_SECRET=self.secret,
                   SPRING_DATA_REDIS_HOST=HOST, SPRING_DATA_REDIS_PORT=self.args.redis_port,
                   MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE="health,prometheus")
        if self.live:
            env.update(SHIELDGATE_PROVIDER="deepseek", DEEPSEEK_API_KEY=self.provider_key,
                       SHIELDGATE_LAB_ENABLED="false")
        else:
            env.update(SHIELDGATE_MODEL_URL=self.mock, SHIELDGATE_UPSTREAM_URI=self.mock,
                       SHIELDGATE_RPM=100000, SHIELDGATE_TPM=50000000)
        if name == "gateway" and not self.live:
            env["SHIELDGATE_LAB_ENABLED"] = "true"
        if self.mcp:
            env.update(SHIELDGATE_MCP_URL=self.mcp, SHIELDGATE_MCP_SECRET=self.mcp_secret)
        if os.getenv("SPRING_DATA_REDIS_PASSWORD"):
            env["SPRING_DATA_REDIS_PASSWORD"] = os.environ["SPRING_DATA_REDIS_PASSWORD"]
        return self.java(name, "shieldgate-gateway", **{**env, **extra})

    def ready(self, name, url):
        for _ in range(600):
            if self.children[name].poll() is not None:
                break
            try:
                headers = {"Authorization": "Bearer " + self.guard_secret} if name == "guard" else {}
                if self.client.get(url, headers=headers, timeout=1).status_code in ((200,) if name == "guard" else (200, 404)):
                    return
            except httpx.HTTPError:
                pass
            time.sleep(0.15)
        raise RuntimeError(f"{name} failed to start. Check {self.directory / (name + '.log')}")

    def launch(self):
        if self.live:
            from scripts.deepseek import provider_key
            self.provider_key = provider_key()
        if not self.redis.ping():
            raise RuntimeError("Redis unavailable")
        self.start_guard()
        self.mcp = None
        if not self.live or self.args.role != "chat":
            self.mcp = self.python("mcp", SHIELDGATE_MCP_SECRET=self.mcp_secret,
                                   SG_TEST_COUNTER=int(self.args.mode == "verify"))
        if not self.live:
            self.mock = self.java("mock", "mock-upstream", MOCK_DELAY_MS=self.args.delay_ms)
        self.url = self.start_gateway()
        self.ready("guard", self.guard + "/health")
        if self.mcp:
            self.ready("mcp", self.mcp + "/health")
        if not self.live:
            self.ready("mock", self.mock + "/")
        self.ready("gateway", self.url + "/actuator/health")
        print(f"Redis PONG, model={self.model}, guard={self.args.backend}, gateway={self.url}", flush=True)

    def token(self, **claims):
        now = int(time.time())
        data = dict(sub="learner", tenant="demo", dept="support", lane="public", role="reader",
                    iss="https://auth.shieldgate.local", aud="shieldgate-chat", iat=now, exp=now + 900)
        return jwt.encode({**data, **claims}, self.secret, algorithm="HS256")

    def headers(self, **claims):
        return {"Authorization": "Bearer " + self.token(**claims)}

    def post(self, text, *, url=None, headers=None, options=None, **claims):
        return self.client.post((url or self.url) + "/v1/chat/completions",
                                json=payload(text, **(options or {})),
                                headers=self.headers(**claims) if headers is None else headers)

    def stop(self, name):
        child = self.children.pop(name)
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=6)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()

    def close(self):
        for name in list(self.children)[::-1]:
            self.stop(name)
        self.client.close()
        self.redis.close()
        for module in ("shieldgate-gateway", "mock-upstream"):
            (self.directory / f"{module}.jar").unlink(missing_ok=True)


def demo(lab):
    print("输入文本或 /json 你好、/tools、/ticket SG-1001、/export support 5、/cut、/quit")
    while True:
        text = input("> ")
        if text == "/quit":
            return
        if text.startswith("/json "):
            reply = lab.post(text[6:], role=lab.args.role, options={"stream": False})
            print("HTTP", reply.status_code, json.dumps(reply.json(), ensure_ascii=False))
            continue
        with lab.client.stream("POST", lab.url + "/v1/chat/completions",
                               json=payload(text), headers=lab.headers(role=lab.args.role)) as reply:
            print("HTTP", reply.status_code, reply.headers.get("x-shieldgate-guard", "-"), flush=True)
            for frame in events(reply):
                if frame == "[DONE]" or "error" in frame or "usage" in frame:
                    print("\n", frame)
                else:
                    print(content(frame), end="", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["verify", "demo", "bench", "evaluate", "deepseek"])
    parser.add_argument("--redis-port", type=int, default=int(os.getenv("SPRING_DATA_REDIS_PORT", "16379")))
    parser.add_argument("--delay-ms", type=int, default=12)
    parser.add_argument("--role", choices=["reader", "manager", "chat"])
    parser.add_argument("--deepseek-model", choices=["deepseek-flash", "deepseek-v4-pro"])
    parser.add_argument("--smoke-test", action="store_true")
    parser.add_argument("--backend", choices=["demo", "promptguard"], default="demo")
    parser.add_argument("--pairs", type=int, default=30)
    parser.add_argument("--concurrency", type=int, default=16)
    parser.add_argument("--ramp-ms", type=int, default=0, help="Spread stream starts over this interval")
    parser.add_argument("--dataset", type=Path)
    args = parser.parse_args()
    if args.mode != "deepseek" and (args.deepseek_model or args.smoke_test):
        parser.error("Real provider options require deepseek mode")
    if args.mode == "deepseek":
        if args.dataset:
            parser.error("Dataset replay is disabled for real providers")
        args.deepseek_model = args.deepseek_model or "deepseek-flash"
        args.role = "chat" if args.smoke_test else args.role or "chat"
    else:
        args.role = args.role or "reader"
    lab = Lab(args)
    try:
        lab.launch()
        if args.mode == "demo":
            demo(lab)
        elif args.mode == "deepseek":
            from scripts.deepseek import run
            run(lab)
        elif args.mode == "verify":
            from scripts.verify import verify
            verify(lab)
        else:
            from scripts.measure import bench, evaluate
            (bench if args.mode == "bench" else evaluate)(lab)
    except (KeyboardInterrupt, EOFError):
        if args.smoke_test:
            raise SystemExit("DeepSeek smoke test interrupted") from None
        print("Stopping local processes")
    finally:
        lab.close()


if __name__ == "__main__":
    main()
