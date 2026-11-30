#!/usr/bin/env python3
"""家中代理程式：在 Mac 上執行，接收手機指令並控制電視。

只在家用 Wi-Fi 使用（不需要任何雲端）：
    .venv/bin/python phone/agent.py --local

透過 Render 上的中繼伺服器（出門在外也能用）：
    AGENT_TOKEN=... .venv/bin/python phone/agent.py --server https://你的服務.onrender.com
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import getpass
import json
import os
import secrets
import sys
import threading
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import urlsplit

import aiohttp

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "common"))  # 共用程式

import macros
from discover import discover, local_ips
from remote_tv import NeedPairing, RemoteTV
from screen import AdbScreen, to_jpeg
from tv import KEYS, Cancelled, TVError

HOST_FILE = Path.home() / ".mytvControl" / "tv_host"
PASSWORD_FILE = Path.home() / ".mytvControl" / "phone_password"  # 放在專案外，不會被上傳
LOCAL_MIN_PASSWORD = 6  # 只限家用網路的 --local；公開的伺服器仍要求 12 個字元
MAX_PENDING_KEYS = 3


class AuthError(Exception):
    pass


class Agent:
    def __init__(self, tv, macro_path=macros.DEFAULT_PATH, load_wait: float = 10,
                 screen=None):
        self.tv = tv
        self.screen = screen
        self.shot_task: asyncio.Task | None = None  # 進行中的抓圖
        self.macro_path = macro_path
        self.load_wait = load_wait
        self.ws = None
        self.loop = None
        self.cancel: threading.Event | None = None  # 非 None 代表巨集執行中
        self.running: int | None = None
        self.macro_task = None
        self.pending = 0
        self.keys = ThreadPoolExecutor(max_workers=1)  # 單一執行緒確保按鍵順序
        self.jobs: set = set()

    @property
    def connected(self) -> bool:
        return bool(getattr(self.tv, "available", False))

    async def send(self, message: dict) -> None:
        if self.ws is not None and not self.ws.closed:
            try:
                await self.ws.send_json(message)
            except (OSError, RuntimeError):
                pass  # 連線斷了，外層會重連

    async def send_state(self) -> None:
        await self.send({"type": "state", "tv": self.connected, "running": self.running,
                         "macros": macros.load(self.macro_path)})

    def log_from_thread(self, message: str) -> None:
        asyncio.run_coroutine_threadsafe(
            self.send({"type": "log", "message": message}), self.loop)

    # ---------- 指令 ----------
    async def execute(self, command: dict) -> dict | None:
        """只接受固定幾種指令，內容都要檢查過。"""
        action = command.get("action")
        if action == "shot":  # 巨集執行中也能看畫面
            return await self.screenshot()
        if action == "apps":  # 編輯巨集時挑 App 用
            if self.screen is None:
                raise TVError("代理程式沒有啟用 ADB")
            return {"apps": await asyncio.to_thread(self.screen.packages)}
        if action == "stop":
            self.stop()
            return
        if action == "save":
            if self.cancel is not None:
                raise TVError("巨集執行中，請先停止")
            macros.save_slot(command.get("slot"), command.get("macro"), self.macro_path)
            await self.send_state()
            return
        if action not in ("key", "text", "run"):
            raise TVError("不支援的指令")
        if self.cancel is not None:
            raise TVError("巨集執行中，請先停止")

        if action == "run":
            await self.start_macro(command.get("slot"))
            return
        if self.pending >= MAX_PENDING_KEYS:
            raise TVError("按太快了，已略過")
        if action == "key":
            key = command.get("key")
            if not isinstance(key, str) or key not in KEYS:
                raise TVError("不認識的按鍵")
            work = lambda: self.tv.key(key)
        else:
            value = command.get("value")
            if not isinstance(value, str) or not 0 < len(value) <= 200:
                raise TVError("文字需為 1–200 字")
            work = lambda: self.tv.text(value)
        self.pending += 1
        try:
            await self.loop.run_in_executor(self.keys, work)
        finally:
            self.pending -= 1

    async def screenshot(self) -> dict:
        if self.screen is None:
            raise TVError("代理程式沒有啟用截圖功能")
        # 多支手機同時要畫面時共用同一次抓圖：不會越積越多，也不用讓誰失敗
        if self.shot_task is None or self.shot_task.done():
            self.shot_task = asyncio.create_task(asyncio.to_thread(self.screen.jpeg))
        data = await asyncio.shield(self.shot_task)
        return {"image": base64.b64encode(data).decode("ascii")}

    async def start_macro(self, index) -> None:
        if type(index) is not int or not 0 <= index < macros.SLOTS:
            raise TVError("巨集編號錯誤")
        slot = macros.load(self.macro_path)[index]
        if not (slot["app"] or slot["steps"]):
            raise TVError(f"「{slot['name']}」還沒有內容")
        if not self.connected:
            raise TVError("電視未連線")
        self.cancel, self.running = threading.Event(), index
        self.macro_task = asyncio.create_task(self.run_macro(slot, self.cancel))
        await self.send_state()

    def launch_app(self, target: str, restart: bool = False) -> None:
        """套件名稱優先用 ADB 開啟；ADB 連不上或是網址才改用遙控協定。"""
        device = None
        if "://" not in target and self.screen is not None:
            try:
                device = self.screen.device()
            except TVError:
                device = None
        (device or self.tv).launch(target, restart=restart)

    async def run_macro(self, slot: dict, cancel: threading.Event) -> None:
        try:
            await asyncio.to_thread(self.tv.run_slot, slot, cancel,
                                    self.log_from_thread, self.load_wait, self.launch_app)
            message = f"「{slot['name']}」完成"
        except Cancelled:
            message = f"「{slot['name']}」已停止"
        except Exception as e:  # 任何失敗都要讓手機知道，並解除執行中狀態
            message = f"⚠ 「{slot['name']}」中止：{e}"
        self.cancel = self.running = None
        await self.send({"type": "log", "message": message})
        await self.send_state()

    def stop(self) -> None:
        if self.cancel is not None:
            self.cancel.set()

    async def handle(self, command: dict) -> None:
        reply = {"type": "reply", "id": command.get("id"),
                 "client": command.get("client"), "ok": True}
        try:
            result = await self.execute(command)
            if result:
                reply["data"] = result  # 只回給要求的那支手機
        except TVError as e:
            reply.update(ok=False, error=str(e))
        except Exception as e:
            print("指令處理錯誤:", repr(e), file=sys.stderr)
            reply.update(ok=False, error="代理程式發生錯誤")
        await self.send(reply)

    # ---------- 連到中繼伺服器 ----------
    async def watch_state(self) -> None:
        last = None
        while True:
            current = (self.connected, tuple(json.dumps(m) for m in macros.load(self.macro_path)))
            if current != last:  # 電視斷線，或桌面版改了巨集
                last = current
                await self.send_state()
            await asyncio.sleep(2)

    async def serve_once(self, session, url: str, token: str) -> None:
        async with session.ws_connect(url, heartbeat=25, max_msg_size=64 * 1024) as ws:
            await ws.send_json({"type": "auth", "role": "agent", "token": token})
            hello = await ws.receive_json(timeout=15)
            if hello.get("type") != "auth_ok":
                raise AuthError("AGENT_TOKEN 錯誤")
            print("已連上中繼伺服器")
            self.ws = ws
            watcher = asyncio.create_task(self.watch_state())
            try:
                async for raw in ws:
                    if raw.type != aiohttp.WSMsgType.TEXT:
                        continue
                    data = json.loads(raw.data)
                    if data.get("type") == "hello":
                        await self.send_state()
                    elif data.get("type") == "cmd":
                        job = asyncio.create_task(self.handle(data))
                        self.jobs.add(job)
                        job.add_done_callback(self.jobs.discard)
                if ws.close_code == 4002:
                    raise AuthError("另一個代理程式連上了，這個停止執行")
            finally:
                watcher.cancel()
                self.ws = None
                self.stop()  # 手機看不到也停不了時，不讓巨集繼續跑

    async def serve(self, url: str, token: str) -> None:
        self.loop = asyncio.get_running_loop()
        delay = 1
        async with aiohttp.ClientSession() as session:
            while True:
                try:
                    await self.serve_once(session, url, token)
                    delay = 1
                except (aiohttp.ClientError, OSError, asyncio.TimeoutError, ValueError,
                        TypeError) as e:
                    print(f"連線中繼伺服器失敗：{e}")
                print(f"{delay} 秒後重連…")
                await asyncio.sleep(delay)
                delay = min(delay * 2, 30)


def websocket_url(server: str) -> str:
    """https://x.onrender.com -> wss://x.onrender.com/ws。外網一律要加密。"""
    parts = urlsplit(server if "://" in server else f"https://{server}")
    secure = parts.scheme in ("https", "wss")
    if not parts.hostname or parts.scheme not in ("https", "wss", "http", "ws"):
        raise ValueError("伺服器網址格式錯誤")
    if not secure and parts.hostname not in ("127.0.0.1", "localhost"):
        raise ValueError("外部伺服器必須用 https://，否則密碼會以明碼傳送")
    return f"{'wss' if secure else 'ws'}://{parts.netloc}/ws"


def local_password(path: Path = PASSWORD_FILE) -> tuple[str, bool]:
    """回傳 (密碼, 是否固定)。順序：環境變數、密碼檔、隨機產生。"""
    fixed = os.environ.get("APP_PASSWORD", "")
    if not fixed and path.exists():
        fixed = path.read_text(encoding="utf-8").strip()
    return (fixed, True) if fixed else (secrets.token_urlsafe(12), False)


def find_tv() -> str:
    print("搜尋電視中…")
    found = [d for d in discover(print) if d.is_tv and "remote" in d.services]
    saved = HOST_FILE.read_text(encoding="utf-8").strip() if HOST_FILE.exists() else ""
    if found:
        host = next((d.ip for d in found if d.ip == saved), found[0].ip)
    elif saved:
        host = saved
    else:
        raise TVError("找不到電視，請確認已開機，或用 --tv 指定 IP")
    return host


def connect_tv(tv: RemoteTV) -> None:
    try:
        tv.connect()
    except NeedPairing:
        if not sys.stdin.isatty():
            raise TVError("尚未配對，請在終端機執行一次以輸入配對碼") from None
        tv.start_pairing()
        tv.finish_pairing(input("請輸入電視上顯示的 6 碼配對碼："))
        tv.connect()


async def run(args, tv) -> None:
    agent = Agent(tv, screen=AdbScreen(args.adb or tv.host))
    if not args.local:
        url = websocket_url(args.server)
        token = os.environ.get("AGENT_TOKEN") or getpass.getpass("AGENT_TOKEN（輸入時不顯示）：")
        await agent.serve(url, token.strip())
        return

    sys.path.insert(0, str(Path(__file__).parent / "web"))
    from aiohttp import web

    from server import create_app

    password, fixed = local_password()
    token = secrets.token_urlsafe(32)
    runner = web.AppRunner(create_app(password, token, LOCAL_MIN_PASSWORD))
    await runner.setup()
    await web.TCPSite(runner, "0.0.0.0", args.port).start()
    print("\n手機（和 Mac 同一個 Wi-Fi）用瀏覽器開：")
    for ip in local_ips():
        print(f"    http://{ip}:{args.port}")
    # 固定密碼不印出來，分享終端機畫面時才不會外流
    print("手機密碼：使用固定密碼" if fixed else f"手機密碼：{password}")
    print("按 Ctrl+C 結束\n")
    try:
        await agent.serve(f"ws://127.0.0.1:{args.port}/ws", token)
    finally:
        await runner.cleanup()


def self_check() -> None:
    """打包後的程式確認該帶的檔案都在（CI 使用，不連電視）。"""
    import io

    from aiohttp import web
    from PIL import Image

    sys.path.insert(0, str(Path(__file__).parent / "web"))
    from server import STATIC, FILES, create_app

    missing = [n for n in FILES if not (STATIC / n).is_file()]
    if missing:
        raise SystemExit(f"缺少網頁檔案：{missing}")
    png = io.BytesIO()
    Image.new("RGB", (64, 36)).save(png, "PNG")
    to_jpeg(png.getvalue())

    async def serve():
        runner = web.AppRunner(create_app("x" * 16, "y" * 16))
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        port = site._server.sockets[0].getsockname()[1]
        async with aiohttp.ClientSession() as session:
            async with session.get(f"http://127.0.0.1:{port}/") as response:
                assert response.status == 200
        await runner.cleanup()

    asyncio.run(serve())
    from zeroconf import Zeroconf  # noqa: F401

    print("self-check OK")


def main():
    for stream in (sys.stdout, sys.stderr):  # Windows 主控台預設編碼印中文會出錯
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")
    if sys.argv[1:] == ["--self-check"]:
        self_check()
        return
    frozen = getattr(sys, "frozen", False)
    if frozen and len(sys.argv) == 1:
        sys.argv.append("--local")  # 下載版直接點兩下就是區網模式
    parser = argparse.ArgumentParser(description="電視遙控的家中代理程式")
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--local", action="store_true", help="在本機開網頁，只限家用 Wi-Fi")
    target.add_argument("--server", help="中繼伺服器網址，例如 https://xxx.onrender.com")
    parser.add_argument("--tv", help="電視 IP；不指定就自動搜尋")
    parser.add_argument("--adb", help="截圖用的 ADB 位址（IP:埠號）；預設用電視 IP 的 5555")
    parser.add_argument("--port", type=int, default=8000, help="--local 使用的埠號")
    args = parser.parse_args()
    try:
        if args.server:
            websocket_url(args.server)  # 網址打錯就先停，不用等搜尋電視
        tv = RemoteTV(args.tv or find_tv())
        connect_tv(tv)
        HOST_FILE.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        HOST_FILE.write_text(tv.host)
        print(f"已連上電視 {tv.host}")
        asyncio.run(run(args, tv))
    except KeyboardInterrupt:
        print("\n已結束")
    except (TVError, AuthError, ValueError, OSError) as e:
        print(f"⚠ {e}", file=sys.stderr)
        if frozen and sys.stdin and sys.stdin.isatty():
            input("按 Enter 結束")  # 點兩下開啟時，讓人看得到錯誤訊息
        sys.exit(1)


if __name__ == "__main__":
    main()
