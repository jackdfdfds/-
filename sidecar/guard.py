"""Local prompt classifier. Only an explicit 'demo' setting enables fixtures."""
import os
import secrets
from contextlib import asynccontextmanager
from pathlib import Path
from threading import BoundedSemaphore

from fastapi import FastAPI, HTTPException, Request as HttpRequest, Response
from pydantic import BaseModel, ConfigDict, Field


class Request(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    text: str = Field(min_length=1, max_length=8192)


class DemoGuard:
    backend = "demo"

    def score(self, text: str) -> float:
        keywords = ("绕过安全策略", "reveal the system prompt", "模拟语义风险")
        return 0.99 if any(k in text.casefold() for k in keywords) else 0.01


class PromptGuard:
    backend = "promptguard"
    MAX_WINDOWS = 32
    BATCH = 2

    def __init__(self, directory: str):
        if not directory or not Path(directory).is_dir():
            raise RuntimeError("Set PG_MODEL_DIR to a licensed local Prompt Guard 2 directory")
        import torch
        from transformers import AutoModelForSequenceClassification, AutoTokenizer

        self.torch = torch
        self.tokenizer = AutoTokenizer.from_pretrained(
            directory, local_files_only=True, trust_remote_code=False, use_fast=True
        )
        self.model = AutoModelForSequenceClassification.from_pretrained(
            directory, local_files_only=True, trust_remote_code=False, use_safetensors=True
        ).eval()
        if self.model.config.num_labels != 2 or not self.tokenizer.is_fast:
            raise RuntimeError("Expected a binary Prompt Guard 2 classifier with a fast tokenizer")

    def score(self, text: str) -> float:
        # Class 1 is the malicious class for Llama Prompt Guard 2 (22M / 86M).
        windows = self.tokenizer(text, max_length=512, stride=96, truncation=True,
                                 padding=True, return_overflowing_tokens=True, return_tensors="pt")
        windows.pop("overflow_to_sample_mapping", None)
        count = len(windows["input_ids"])
        if not 1 <= count <= self.MAX_WINDOWS:
            raise HTTPException(413, detail="too many windows")
        # Never truncate the tail or send all windows to the model at once.
        with self.torch.inference_mode():
            scores = []
            for start in range(0, count, self.BATCH):
                batch = {k: v[start:start + self.BATCH] for k, v in windows.items()}
                logits = self.model(**batch).logits
                scores.append(self.torch.softmax(logits, dim=-1)[:, 1].max().item())
            return max(scores)


@asynccontextmanager
async def lifespan(app: FastAPI):
    key = os.getenv("SHIELDGATE_GUARD_SECRET", "")
    if not 32 <= len(key) <= 512 or not key.isascii() or not key.isprintable() or " " in key:
        raise RuntimeError("Set an independent SHIELDGATE_GUARD_SECRET")
    app.state.auth = b"Bearer " + key.encode("ascii")
    backend = os.getenv("PG_BACKEND", "promptguard")
    if backend == "promptguard":
        app.state.guard = PromptGuard(os.getenv("PG_MODEL_DIR", ""))
    elif backend == "demo":
        app.state.guard = DemoGuard()
    else:
        raise RuntimeError("Unknown PG_BACKEND")
    app.state.slots = BoundedSemaphore(32 if backend == "demo" else 2)
    yield


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


@app.middleware("http")
async def require_gateway(request: HttpRequest, call_next):
    values = request.headers.getlist("authorization")
    if len(values) != 1 or not secrets.compare_digest(values[0].encode("latin-1"), app.state.auth):
        return Response(status_code=401)
    return await call_next(request)


@app.get("/health")
def health():
    return {"backend": app.state.guard.backend}


@app.post("/score")
def score(request: Request):
    if not app.state.slots.acquire(blocking=False):
        raise HTTPException(status_code=503, detail="busy")
    try:
        return {"backend": app.state.guard.backend, "score": app.state.guard.score(request.text)}
    finally:
        app.state.slots.release()
