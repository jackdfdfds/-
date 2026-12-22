"""Loopback-only fixtures for the verification replica. Never imported by either real service."""
import os
import secrets

from fastapi import HTTPException, Request

from sidecar import guard, mcp


def create_app():
    # Use the real MCP authorization and nonce checks in this isolated test process.
    mcp.TICKETS["SG-1001"] = ("support", "模拟语义风险")
    mcp.TICKETS["SG-2001"] = ("finance", "模拟长工单" * 400)
    auth = "Bearer " + os.environ["SHIELDGATE_GUARD_SECRET"]

    @mcp.app.post("/score")
    def score(request: Request, body: guard.Request):
        headers = request.headers.getlist("authorization")
        if len(headers) != 1 or not secrets.compare_digest(headers[0], auth):
            raise HTTPException(401)
        # Force a guard outage only on the returned preview, after the initial prompt passed.
        if body.text.startswith("预览 "):
            raise HTTPException(503)
        return {"backend": "demo", "score": guard.DemoGuard().score(body.text)}

    return mcp.app
