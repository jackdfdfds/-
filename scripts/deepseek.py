"""Opt-in, single-turn DeepSeek client. Provider requests go through the local gateway."""
import getpass
import os
import sys
import warnings

import httpx

from scripts.lab import content, events, payload


def provider_key():
    key = os.getenv("DEEPSEEK_API_KEY", "").strip()
    if not key and sys.stdin.isatty():
        # Refuse getpass's visible fallback on terminals without echo control.
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            try:
                key = getpass.getpass("本次使用的 DeepSeek API Key（不回显、不保存）> ").strip()
            except getpass.GetPassWarning:
                raise SystemExit("终端无法隐藏输入，请在本机配置 DEEPSEEK_API_KEY。") from None
    if not key or not key.isascii() or not key.isprintable() or " " in key:
        raise SystemExit("需要有效的 DEEPSEEK_API_KEY。请在本机交互终端输入，不要把密钥发到聊天中。")
    return key


HINTS = {
    "model_auth_failed": "请检查本机 DeepSeek API Key 的有效性。",
    "model_insufficient_balance": "DeepSeek 返回余额不足，请检查开放平台余额。",
    "model_rate_limited": "DeepSeek 上游限流，请稍后再试。",
    "model_timeout": "上游等待超时，未自动重试。",
    "model_connection_failed": "网关无法连接 api.deepseek.com，请检查网络与 TLS。",
    "model_request_rejected": "上游拒绝了请求，请检查模型是否可用及请求格式。",
    "prompt_rejected": "网关拦截了本次输入。",
    "tool_denied": "工具请求未通过授权或参数校验。",
    "guard_unavailable": "安全侧车不可用，已拒绝请求。",
    "quota_unavailable": "Redis 不可用，已拒绝请求。",
}


def stream_once(lab, text):
    smoke = lab.args.smoke_test
    body = payload(text, max_tokens=64 if smoke else 512)
    finish = None
    usage = None
    chunks = 0
    done = False
    with lab.client.stream("POST", lab.url + "/v1/chat/completions", json=body,
                           headers=lab.headers(role=lab.args.role)) as reply:
        print("HTTP", reply.status_code, "requestId=" + reply.headers.get("x-request-id", "-"), flush=True)
        for frame in events(reply):
            if frame == "[DONE]":
                done = True
                break
            if "error" in frame:
                code = frame["error"]["code"]
                print("\n", code, HINTS.get(code, "请用 requestId 检查本地网关日志。"))
                return False
            if frame.get("choices"):
                finish = frame["choices"][0].get("finish_reason") or finish
                part = content(frame)
                if part:
                    chunks += 1
                    print(part, end="", flush=True)
            if frame.get("usage"):
                usage = frame["usage"]
    print()
    if reply.status_code != 200 or not done or not chunks or not finish:
        print("未收到完整的文本和结束事件。")
        return False
    print(f"[DONE] finish={finish} chunks={chunks}", end=" ")
    if not usage:
        print("未收到完整 usage，网关保留缺少用量的那一轮预占。")
        return not smoke
    print(f"input={usage['prompt_tokens']} output={usage['completion_tokens']} total={usage['total_tokens']}")
    return usage["total_tokens"] > 0 and usage["prompt_tokens"] + usage["completion_tokens"] == usage["total_tokens"]


def run(lab):
    print(f"DeepSeek 官方 API · {lab.model} · {lab.args.role} · 日志目录 .local/{lab.run_id}")
    print("将向真实模型发送经网关处理的内容，按实际用量计费。请只使用合成数据。")
    if lab.args.smoke_test:
        try:
            passed = stream_once(lab, "请用一句简短的中文解释什么是流式响应。")
        except httpx.HTTPError:
            raise SystemExit("本地网关连接中断，未自动重试。") from None
        if not passed:
            raise SystemExit("DeepSeek 真实链路检查失败")
        print("PASS DeepSeek streaming, finish, usage and [DONE]")
        return
    print("每次提问独立处理。输入 /quit 退出。")
    while True:
        text = input("> ").strip()
        if text == "/quit":
            return
        if not text:
            continue
        if text.startswith("/"):
            print("真实模式请使用自然语言提问。/quit 退出。")
            continue
        try:
            stream_once(lab, text)
        except httpx.HTTPError:
            print("本地网关连接中断，未自动重试。")
