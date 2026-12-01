"""透過 Android TV 遙控協定 v2 控制電視：不用開偵錯，第一次要配對。

限制：不能抓畫面、不能列出 App、不能強制關閉 App。
"""
from __future__ import annotations

import asyncio
import concurrent.futures
import os
import secrets
import threading
import time
from pathlib import Path

from androidtvremote2 import AndroidTVRemote, CannotConnect, ConnectionClosed, InvalidAuth

from tv import KEYS, MacroRunner, TVError, parse_host

CLIENT_NAME = "mytvControl"
# 配對用的憑證和私鑰放在家目錄，不放專案資料夾，避免跟著程式一起分享出去
CERT_DIR = Path.home() / ".mytvControl"

REMOTE_KEYS = {
    "up": "DPAD_UP", "down": "DPAD_DOWN", "left": "DPAD_LEFT", "right": "DPAD_RIGHT",
    "enter": "DPAD_CENTER", "back": "BACK", "home": "HOME", "menu": "MENU",
    "volup": "VOLUME_UP", "voldown": "VOLUME_DOWN", "mute": "VOLUME_MUTE",
    "play": "MEDIA_PLAY_PAUSE", "rewind": "MEDIA_REWIND", "forward": "MEDIA_FAST_FORWARD",
    "chup": "CHANNEL_UP", "chdown": "CHANNEL_DOWN",
    "power": "POWER", "wake": "WAKEUP", "sleep": "SLEEP", "del": "DEL",
    **{str(n): str(n) for n in range(10)},
}


class NeedPairing(TVError):
    pass


def client_name(cert: Path) -> str:
    """沿用現有憑證的名稱；新憑證加亂數，免得兩台電腦同名、配對互相取代。"""
    if cert.exists():
        try:
            from cryptography import x509
            from cryptography.x509.oid import NameOID

            subject = x509.load_pem_x509_certificate(cert.read_bytes()).subject
            return str(subject.get_attributes_for_oid(NameOID.COMMON_NAME)[0].value)
        except (OSError, ValueError, IndexError):
            return CLIENT_NAME
    return f"{CLIENT_NAME}-{secrets.token_hex(3)}"


_loop: asyncio.AbstractEventLoop | None = None
_loop_lock = threading.Lock()


def _event_loop() -> asyncio.AbstractEventLoop:
    """套件是 asyncio 寫的，用一條背景執行緒跑，其他地方照一般函式呼叫。"""
    global _loop
    with _loop_lock:
        if _loop is None:
            _loop = asyncio.new_event_loop()
            threading.Thread(target=_loop.run_forever, daemon=True).start()
        return _loop


class RemoteTV(MacroRunner):
    can_screenshot = False
    can_list_apps = False

    def __init__(self, host: str, cert_dir: Path | None = None, factory=AndroidTVRemote):
        self.host = parse_host(host).partition(":")[0]  # 埠號固定，忽略使用者填的
        self.serial = self.host
        self.cert_dir = Path(cert_dir or CERT_DIR)
        self.factory = factory
        self.remote = None
        self.available = False

    def _call(self, coroutine, timeout: float = 15):
        future = asyncio.run_coroutine_threadsafe(coroutine, _event_loop())
        try:
            return future.result(timeout)
        except concurrent.futures.TimeoutError:
            future.cancel()
            raise TVError("電視沒有回應，可能睡眠或離線") from None
        except InvalidAuth:
            raise NeedPairing("需要配對") from None
        except CannotConnect:
            raise TVError(f"連不到 {self.host}，確認電視開機且在同一個網路") from None
        except ConnectionClosed as e:
            raise TVError(f"連線被中斷：{e}") from None
        except (OSError, ValueError) as e:
            raise TVError(str(e)) from None

    async def _create(self):
        if self.remote is None:
            self.cert_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
            cert, key = self.cert_dir / "cert.pem", self.cert_dir / "key.pem"
            self.remote = self.factory(client_name(cert), str(cert), str(key), self.host)
            await self.remote.async_generate_cert_if_missing()
            if key.exists():
                os.chmod(key, 0o600)
            self.remote.add_is_available_updated_callback(self._set_available)
        return self.remote

    def _set_available(self, value: bool) -> None:
        self.available = value

    # ---------- 配對 ----------
    def start_pairing(self) -> None:
        """電視會顯示 6 碼配對碼。"""
        async def run():
            await (await self._create()).async_start_pairing()

        self._call(run())

    def finish_pairing(self, code: str) -> None:
        code = code.strip().replace(" ", "")
        if len(code) != 6 or any(c not in "0123456789abcdefABCDEF" for c in code):
            self.disconnect()
            raise TVError("配對碼是 6 個字元（數字或 A–F）")

        async def run():
            await self.remote.async_finish_pairing(code)

        try:
            self._call(run())
        except NeedPairing:
            self.disconnect()
            raise TVError("配對碼不正確，請按「連線」重新配對") from None

    # ---------- 控制 ----------
    def connect(self) -> None:
        async def run():
            remote = await self._create()
            await remote.async_connect()
            remote.keep_reconnecting()  # 斷線時自動重連

        self._call(run())
        self.available = True

    def disconnect(self) -> None:
        async def run():
            if self.remote:
                self.remote.disconnect()

        self.available = False
        self._call(run())

    def _send(self, action) -> None:
        async def run():
            if not (self.remote and self.available):
                raise ConnectionClosed("連線已中斷，正在嘗試重連，請稍後再試")
            action(self.remote)

        self._call(run(), timeout=5)

    def key(self, name: str) -> None:
        if name not in KEYS:
            raise TVError(f"不認識的按鍵：{name}")
        if name == "wake":
            # 有些電視不理會 WAKEUP；只在確定沒開時按電源，避免把開著的電視關掉
            if self.remote is not None and self.remote.is_on is False:
                name = "power"
        self._send(lambda r: r.send_key_command(REMOTE_KEYS[name]))

    def text(self, value: str) -> None:
        if not value or not value.isprintable():
            raise TVError("文字內容無法送出")
        self._send(lambda r: r.send_text(value))

    def launch(self, package: str, restart: bool = False) -> None:
        """package 可以是套件名稱，或 App 支援的網址（例如 https://...）。"""
        package = package.strip()
        if not package or any(c.isspace() for c in package):
            raise TVError("請輸入 App 套件名稱或網址")
        if restart:  # 協定不能強制關閉 App，只能先回首頁
            self.key("home")
            time.sleep(1)
        self._send(lambda r: r.send_launch_app_command(package))

    def screenshot(self) -> bytes:
        raise TVError("遙控協定不能抓畫面，需改用 ADB 模式")

    def packages(self) -> list[str]:
        raise TVError("遙控協定不能讀取 App 清單，請自行輸入套件名稱")
