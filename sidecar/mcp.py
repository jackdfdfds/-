"""Stateless JSON-response subset of MCP Streamable HTTP for synthetic work orders."""
import os
from contextlib import asynccontextmanager

import jwt
from fastapi import FastAPI, HTTPException, Request, Response

VERSION = "2025-11-25"
TICKETS = {
    "SG-1001": ("support", "SG-1001 已受理，回电 13800138000"),
    "SG-2001": ("finance", "SG-2001 发票已核验，联系 finance@example.test"),
}
TOOLS = {
    "get_ticket": {
        "name": "get_ticket", "description": "Get one ticket in your department by ticket ID.",
        "inputSchema": {"type": "object", "properties": {"id": {"type": "string", "pattern": "^SG-[0-9]{4}$"}},
                        "required": ["id"], "additionalProperties": False},
    },
    "export_tickets": {
        "name": "export_tickets", "description": "Preview up to 20 tickets in your own department.",
        "inputSchema": {"type": "object", "properties": {"department": {"type": "string"},
                        "limit": {"type": "integer", "minimum": 1, "maximum": 20}},
                        "required": ["department", "limit"], "additionalProperties": False},
    },
}


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.key = os.environ.get("SHIELDGATE_MCP_SECRET", "")
    if len(app.state.key.encode()) < 32:
        raise RuntimeError("Set a dedicated SHIELDGATE_MCP_SECRET (at least 32 bytes)")
    app.state.executed = 0
    yield


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


def authenticate(request: Request) -> dict:
    auth = request.headers.get("authorization", "")
    if not auth.startswith("Bearer "):
        raise HTTPException(401)
    try:
        claims = jwt.decode(auth[7:], app.state.key, algorithms=["HS256"],
                            issuer="https://gateway.shieldgate.local", audience="shieldgate-mcp",
                            options={"require": ["exp", "sub", "iat", "jti", "scope", "tenant", "dept", "role"]})
    except jwt.InvalidTokenError:
        raise HTTPException(401) from None
    if (claims["tenant"] != "demo" or claims["dept"] not in ("support", "finance")
            or claims["role"] not in ("reader", "manager")
            or claims["scope"] not in TOOLS
            or (claims["scope"] == "export_tickets" and claims["role"] != "manager")
            or claims["exp"] - claims["iat"] > 30):
        raise HTTPException(403)
    return claims


def execute(claims: dict, params: dict) -> str:
    args = params.get("arguments")
    name = params.get("name")
    if name != claims["scope"] or not isinstance(args, dict) or set(params) != {"name", "arguments"}:
        raise HTTPException(403)
    if name == "get_ticket":
        if set(args) != {"id"} or type(args["id"]) is not str:
            raise HTTPException(403)
        ticket = TICKETS.get(args["id"])
        if ticket is None or ticket[0] != claims["dept"]:
            raise HTTPException(403)
        result = ticket[1]
    else:
        if (claims["role"] != "manager" or set(args) != {"department", "limit"}
                or args["department"] != claims["dept"]
                or type(args["limit"]) is not int or not 1 <= args["limit"] <= 20):
            raise HTTPException(403)
        rows = [text for department, text in TICKETS.values() if department == claims["dept"]]
        result = "预览 " + " | ".join(rows[:args["limit"]])
    app.state.executed += 1
    return result


@app.get("/health")
def health():
    # Counts only, enabled by the isolated integration test launcher.
    return {"executed": app.state.executed} if os.getenv("SG_TEST_COUNTER") == "1" else {"ok": True}


@app.post("/mcp")
async def rpc(request: Request):
    if request.headers.get("origin") is not None:
        raise HTTPException(403)
    claims = authenticate(request)
    if request.headers.get("mcp-protocol-version", VERSION) != VERSION:
        raise HTTPException(400)
    try:
        body = await request.json()
    except ValueError:
        raise HTTPException(400) from None
    if not isinstance(body, dict) or body.get("jsonrpc") != "2.0":
        raise HTTPException(400)
    method = body.get("method")
    if method == "notifications/initialized" and "id" not in body:
        return Response(status_code=202)
    if type(body.get("id")) not in (str, int) or not isinstance(body.get("params", {}), dict):
        raise HTTPException(400)
    envelope = {"jsonrpc": "2.0", "id": body["id"]}
    if method == "initialize":
        result = {"protocolVersion": VERSION, "capabilities": {"tools": {}},
                  "serverInfo": {"name": "shieldgate-tickets", "version": "1"}}
    elif method == "tools/list":
        result = {"tools": [TOOLS[claims["scope"]]]}
    elif method == "tools/call":
        text = execute(claims, body.get("params", {}))
        result = {"content": [{"type": "text", "text": text}], "isError": False}
    else:
        return {**envelope, "error": {"code": -32601, "message": "Method not found"}}
    return {**envelope, "result": result}
