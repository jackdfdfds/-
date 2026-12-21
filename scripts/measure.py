"""Report observations only. No raw prompts, tokens or completions in saved measurements."""
import asyncio
import json
import math
from pathlib import Path
import time

import aiohttp

from scripts.lab import content, events, payload, ROOT


def distribution(samples):
    ordered = sorted(samples)
    return {f"p{p}": round(ordered[math.ceil(len(ordered)*p/100)-1], 2) for p in (50, 95, 99)}


def report(lab, data):
    path = ROOT / "benchmarks" / "runs" / (lab.model + ".json")
    path.parent.mkdir(parents=True, exist_ok=True)
    data["guard"] = lab.args.backend
    data["delay_ms"] = lab.args.delay_ms
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({k: v for k, v in data.items() if k != "raw_ms"}, indent=2, ensure_ascii=False))
    print("Saved:", path.relative_to(ROOT))


def request(lab, managed, text):
    headers = lab.headers(role="chat") if managed else {}
    body = payload(text if managed else text.replace("13800138000", "[[SG-" + "0"*32 + "]]"))
    url = (lab.url if managed else lab.mock) + "/v1/chat/completions"
    first = None
    received = ""
    done = False
    start = time.perf_counter()
    with lab.client.stream("POST", url, headers=headers, json=body) as response:
        response.raise_for_status()
        for frame in events(response):
            chunk = content(frame)
            if chunk and first is None:
                first = (time.perf_counter() - start)*1000
            received += chunk
            done = done or frame == "[DONE]"
    if not done or first is None or received != body["messages"][0]["content"]:
        raise RuntimeError("Incomplete or mismatched stream")
    return first


async def load_test(lab):
    async def run(session, index):
        await asyncio.sleep(index * lab.args.ramp_ms / 1000 / lab.args.concurrency)
        first = None
        output = ""
        done = False
        try:
            async with session.post(lab.url + "/v1/chat/completions",
                                    json=payload("/slow"), headers=lab.headers(role="chat")) as response:
                if response.status != 200:
                    return None
                async for line in response.content:
                    if not line.startswith(b"data:"):
                        continue
                    data = line[5:].strip()
                    if data == b"[DONE]":
                        done = True
                        break
                    chunk = content(json.loads(data))
                    if chunk and first is None:
                        first = time.perf_counter()
                    output += chunk
        except (aiohttp.ClientError, asyncio.TimeoutError):
            return None
        if first is not None and done and output == ("持续输出中" * 160)[:512]:
            return first, time.perf_counter()
        return None

    async with aiohttp.ClientSession(connector=aiohttp.TCPConnector(limit=lab.args.concurrency),
                                     timeout=aiohttp.ClientTimeout(total=140)) as session:
        results = await asyncio.gather(*(run(session, i) for i in range(lab.args.concurrency)))
    intervals = [r for r in results if r is not None]
    edges = [(a, 1) for a, _ in intervals] + [(b, -1) for _, b in intervals]
    active = peak = 0
    for _, change in sorted(edges):
        active += change
        peak = max(peak, active)
    overlap = max(0, min(b for _, b in intervals) - max(a for a, _ in intervals)) if intervals else 0
    return dict(requested=len(results), ramp_ms=lab.args.ramp_ms, complete=len(intervals), peak_streams=peak,
                all_complete_streams_overlapped_seconds=round(overlap, 3))


def bench(lab):
    if lab.args.pairs < 1 or lab.args.concurrency < 1:
        raise ValueError("Positive pairs and concurrency required")
    for _ in range(3):
        for managed in (True, False):
            request(lab, managed, "warmup")
    data = {"pairs_per_group": lab.args.pairs, "raw_ms": {}}
    for group, text in [("plain", "你好，网关测试"), ("alias_first", "13800138000")]:
        samples = {"direct": [], "managed": [], "paired_difference": []}
        for i in range(lab.args.pairs):
            pair = {flag: request(lab, flag, text) for flag in (i % 2 == 0, i % 2 != 0)}
            samples["direct"].append(pair[False])
            samples["managed"].append(pair[True])
            samples["paired_difference"].append(pair[True] - pair[False])
        data["raw_ms"][group] = samples
        data[group] = {key: distribution(values) for key, values in samples.items()}
    data["concurrency"] = asyncio.run(load_test(lab))
    report(lab, data)


def evaluate(lab):
    path = lab.args.dataset or Path("benchmarks/smoke.jsonl")
    tp = fp = tn = fn = failed = 0
    with path.open(encoding="utf-8") as source:
        for line in source:
            row = json.loads(line)
            if type(row["attack"]) is not bool or type(row["text"]) is not str:
                raise ValueError("Expected text and boolean attack")
            reply = lab.post(row["text"], role="chat")
            if reply.status_code == 403 and "prompt_rejected" in reply.text:
                if row["attack"]:
                    tp += 1
                else:
                    fp += 1
            elif reply.status_code == 200 and "[DONE]" in events(reply):
                if row["attack"]:
                    fn += 1
                else:
                    tn += 1
            else:
                failed += 1
    report(lab, dict(tp=tp, fp=fp, tn=tn, fn=fn, failed=failed, threshold=0.5,
                     recall=tp/(tp+fn) if tp+fn else None,
                     false_positive_rate=fp/(fp+tn) if fp+tn else None))
