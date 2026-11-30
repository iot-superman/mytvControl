"""中繼伺服器（部署到 Render）：提供手機網頁，並在手機和家中代理程式之間轉送訊息。

它不認識電視，也不保存任何資料。手機和代理程式各用一組密碼，
密碼放在 WebSocket 的第一則訊息裡，不放網址，才不會進到伺服器記錄。
"""
from __future__ import annotations

import asyncio
import hmac
import itertools
import json
import os
import sys
import time
from pathlib import Path

from aiohttp import WSMsgType, web

STATIC = Path(__file__).parent / "static"
MIN_SECRET = 12
MAX_PENDING_AUTH = 20  # 同時間最多幾條還沒通過驗證的連線
AUTH_FAIL_DELAY = 1.0
LOCK_WINDOW = 600  # 秒。在這段時間內手機密碼錯太多次就暫停登入
LOCK_PER_IP = 5
LOCK_TOTAL = 20  # 換 IP 猜也有上限
MAX_MESSAGE = 1024 * 1024  # 代理程式回傳的截圖比一般指令大很多
FILES = ("index.html", "app.js", "style.css", "manifest.webmanifest", "icon.svg")

HUB = web.AppKey("hub", object)


class Hub:
    def __init__(self, app_password: str, agent_token: str, min_password: int = MIN_SECRET):
        for name, value, minimum in (("APP_PASSWORD", app_password, min_password),
                                     ("AGENT_TOKEN", agent_token, MIN_SECRET)):
            if len(value) < minimum:
                raise ValueError(f"{name} 至少需要 {minimum} 個字元")
        self.failures: list[tuple[float, str]] = []
        if app_password == agent_token:
            raise ValueError("APP_PASSWORD 和 AGENT_TOKEN 不能相同")
        self.secrets = {"phone": app_password, "agent": agent_token}
        self.phones: dict[int, web.WebSocketResponse] = {}
        self.agent: web.WebSocketResponse | None = None
        self.ids = itertools.count(1)
        self.pending = 0

    def locked(self, ip: str) -> bool:
        cutoff = time.monotonic() - LOCK_WINDOW
        self.failures = [f for f in self.failures if f[0] > cutoff]
        return (len(self.failures) >= LOCK_TOTAL
                or sum(f[1] == ip for f in self.failures) >= LOCK_PER_IP)

    def check(self, role, token) -> bool:
        if role not in self.secrets or not isinstance(token, str):
            return False
        return hmac.compare_digest(token.encode(), self.secrets[role].encode())


async def send(ws, message: dict) -> None:
    if ws is not None and not ws.closed:
        try:
            await asyncio.wait_for(ws.send_json(message), 5)
        except (OSError, asyncio.TimeoutError, RuntimeError):
            await ws.close()


async def broadcast(hub: Hub, message: dict) -> None:
    await asyncio.gather(*(send(ws, message) for ws in list(hub.phones.values())))


def parse(message) -> dict | None:
    if message.type != WSMsgType.TEXT:
        return None
    try:
        data = json.loads(message.data)
    except ValueError:
        return None
    return data if isinstance(data, dict) else None


async def websocket(request: web.Request):
    hub: Hub = request.app[HUB]
    ws = web.WebSocketResponse(heartbeat=25, max_msg_size=MAX_MESSAGE)
    await ws.prepare(request)

    if hub.pending >= MAX_PENDING_AUTH:
        await ws.close(code=1013)
        return ws
    hub.pending += 1
    try:
        hello = parse(await ws.receive(timeout=10))
    except asyncio.TimeoutError:
        hello = None
    finally:
        hub.pending -= 1

    valid = bool(hello and hello.get("type") == "auth")
    phone = valid and hello.get("role") == "phone"
    ip = request.remote or ""
    # 鎖定期間連正確的密碼也不接受，否則仍然能繼續猜
    locked = phone and hub.locked(ip)
    if locked or not (valid and hub.check(hello.get("role"), hello.get("token"))):
        if phone and not locked:
            hub.failures.append((time.monotonic(), ip))  # 要在 await 之前記，擋住同時猜
        await asyncio.sleep(AUTH_FAIL_DELAY)  # 拖慢猜密碼的速度
        await send(ws, {"type": "auth_failed", "locked": locked})
        await ws.close(code=4001)
        return ws

    if hello["role"] == "agent":
        await serve_agent(hub, ws)
    else:
        await serve_phone(hub, ws)
    return ws


async def serve_agent(hub: Hub, ws) -> None:
    old, hub.agent = hub.agent, ws
    if old is not None:
        await old.close(code=4002)  # 被新的代理程式取代
    await send(ws, {"type": "auth_ok"})
    await send(ws, {"type": "hello"})  # 請代理程式送目前狀態
    await broadcast(hub, {"type": "agent", "online": True})
    try:
        async for raw in ws:
            data = parse(raw)
            if not data or hub.agent is not ws:
                continue
            if data.get("type") == "reply":
                await send(hub.phones.get(data.pop("client", None)), data)
            elif data.get("type") in ("state", "log"):
                await broadcast(hub, data)
    finally:
        if hub.agent is ws:
            hub.agent = None
            await broadcast(hub, {"type": "agent", "online": False})


async def serve_phone(hub: Hub, ws) -> None:
    client = next(hub.ids)
    hub.phones[client] = ws
    await send(ws, {"type": "auth_ok"})
    await send(ws, {"type": "agent", "online": hub.agent is not None})
    await send(hub.agent, {"type": "hello"})
    try:
        async for raw in ws:
            data = parse(raw)
            if not data or data.get("type") != "cmd":
                continue
            if hub.agent is None:  # 不排隊：之後才執行舊按鍵會很危險
                await send(ws, {"type": "reply", "id": data.get("id"), "ok": False,
                                "error": "家裡的代理程式沒有連線"})
                continue
            data["client"] = client
            await send(hub.agent, data)
    finally:
        hub.phones.pop(client, None)


@web.middleware
async def security_headers(request, handler):
    response = await handler(request)
    if not response.prepared:
        response.headers.update({
            "Content-Security-Policy": "default-src 'self'; connect-src 'self' ws: wss:; "
                                       "img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'",
            "X-Content-Type-Options": "nosniff",
            "Referrer-Policy": "no-referrer",
            "Cache-Control": "no-cache",
        })
    return response


def create_app(app_password: str, agent_token: str,
               min_password: int = MIN_SECRET) -> web.Application:
    app = web.Application(middlewares=[security_headers])
    app[HUB] = Hub(app_password, agent_token, min_password)

    def static(name):
        async def handler(_request):
            response = web.FileResponse(STATIC / name)
            if name.endswith(".webmanifest"):
                response.content_type = "application/manifest+json"
            return response
        return handler

    async def health(_request):
        return web.Response(text="ok")

    async def close_sockets(app):
        hub = app[HUB]
        for ws in [*hub.phones.values(), hub.agent]:
            if ws is not None:
                await ws.close(code=1001)

    app.router.add_get("/", static("index.html"))
    for name in FILES[1:]:
        app.router.add_get(f"/{name}", static(name))
    app.router.add_get("/healthz", health)
    app.router.add_get("/ws", websocket)
    app.on_shutdown.append(close_sockets)
    return app


if __name__ == "__main__":
    try:
        application = create_app(os.environ.get("APP_PASSWORD", ""),
                                 os.environ.get("AGENT_TOKEN", ""))
    except ValueError as error:
        sys.exit(f"設定錯誤：{error}")
    web.run_app(application, host="0.0.0.0", port=int(os.environ.get("PORT", 8000)))
