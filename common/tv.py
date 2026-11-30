"""透過 ADB 控制 Android TV 的核心（不依賴 Qt，可單獨在腳本裡使用）。"""
from __future__ import annotations

import os
import re
import shlex
import shutil
import subprocess
import threading
from pathlib import Path

KEYS = {
    "up": 19, "down": 20, "left": 21, "right": 22, "enter": 23,
    "back": 4, "home": 3, "menu": 82,
    "volup": 24, "voldown": 25, "mute": 164,
    "play": 85, "rewind": 89, "forward": 90,
    "chup": 166, "chdown": 167,
    "power": 26, "wake": 224, "sleep": 223,
    "del": 67, **{str(n): 7 + n for n in range(10)},
}

PNG_MAGIC = b"\x89PNG\r\n\x1a\n"


class TVError(Exception):
    pass


class Cancelled(TVError):
    pass


ADB_PATH_FILE = Path.home() / ".mytvControl" / "adb_path"  # 使用者在設定精靈指定的位置
ADB_NAME = "adb.exe" if os.name == "nt" else "adb"
NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)  # Windows 打包版執行 adb 時不閃黑視窗


def adb_candidates() -> list[str | None]:
    try:
        saved = ADB_PATH_FILE.read_text(encoding="utf-8").strip()
    except (OSError, UnicodeDecodeError):
        saved = None
    candidates = [os.environ.get("ADB"), saved, shutil.which("adb")]
    sdks = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
            str(Path.home() / "Library/Android/sdk"), str(Path.home() / "Android/Sdk")]
    if os.environ.get("LOCALAPPDATA"):
        sdks.append(os.path.join(os.environ["LOCALAPPDATA"], "Android", "Sdk"))
    candidates += [os.path.join(sdk, "platform-tools", ADB_NAME) for sdk in sdks if sdk]
    # 從 Finder 開啟的 .app 拿不到終端機的 PATH，所以直接檢查常見位置
    candidates += ["/opt/homebrew/bin/adb", "/usr/local/bin/adb",
                   str(Path.home() / "platform-tools" / ADB_NAME),
                   str(Path.home() / "Downloads" / "platform-tools" / ADB_NAME)]
    return candidates


def find_adb() -> str:
    for c in adb_candidates():
        if c and os.path.isfile(c):
            return c
    raise TVError("找不到 adb。請開啟「設定精靈」安裝或指定 adb 的位置")


def save_adb_path(path: str) -> None:
    """確認選到的真的是 adb 才記下來。"""
    try:
        p = subprocess.run([path, "version"], capture_output=True, timeout=10,
                           creationflags=NO_WINDOW)
    except (OSError, subprocess.TimeoutExpired) as e:
        raise TVError(f"無法執行這個檔案：{e}") from None
    if b"Android Debug Bridge" not in p.stdout:
        raise TVError("這個檔案不是 adb")
    try:
        ADB_PATH_FILE.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        ADB_PATH_FILE.write_text(path, encoding="utf-8")
    except OSError as e:
        raise TVError(f"無法儲存 adb 位置：{e}") from None


# open: 後面接套件名稱或網址
OPEN_TARGET = re.compile(r"[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+|[A-Za-z][A-Za-z0-9+.\-]*://\S+")


def parse_steps(text: str) -> list[tuple[str, object]]:
    """'open:com.x.tv wait:8 down*3' -> [('open','com.x.tv'), ('wait',8.0), ...]"""
    steps: list[tuple[str, object]] = []
    for original in text.replace(",", " ").replace("，", " ").split():
        if original[:5].lower() == "open:":
            target = original[5:]  # 套件名稱分大小寫，不能轉小寫
            if not OPEN_TARGET.fullmatch(target):
                raise TVError(f"open: 後面要接 App 套件名稱或網址：{original}")
            steps.append(("open", target))
            continue
        token = original.lower()
        if token.startswith("wait:"):
            try:
                seconds = float(token[5:])
            except ValueError:
                raise TVError(f"等待秒數格式錯誤：{token}") from None
            if not 0 <= seconds <= 600:
                raise TVError(f"等待秒數需在 0–600：{token}")
            steps.append(("wait", seconds))
            continue
        name, star, count = token.partition("*")
        if name not in KEYS:
            raise TVError(f"不認識的按鍵：{name}")
        if star and not (re.fullmatch(r"[0-9]+", count) and 1 <= int(count) <= 50):
            raise TVError(f"重複次數需為 1–50：{token}")
        steps.extend([("key", name)] * (int(count) if star else 1))
    return steps


def parse_host(host: str) -> str:
    host = host.strip()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.\-]*(:[0-9]{1,5})?", host):
        raise TVError("請輸入電視 IP，例如 192.168.31.50")
    return host


class MacroRunner:
    """按鍵腳本流程，ADB 和遙控協定兩種模式共用。子類別需提供 key() 和 launch()。"""

    def run_macro(self, package: str, steps: str, load: float = 10, gap: float = 1.0,
                  cancel: threading.Event | None = None, log=lambda msg: None,
                  repeat: int = 1, wake: bool = True, launcher=None) -> None:
        """喚醒 -> (重開 App -> 等待載入) -> 依序送按鍵。package 空白則只送按鍵。"""
        parsed = parse_steps(steps)  # 先檢查完，避免做到一半才發現打錯字
        launch = launcher or self.launch  # 有 ADB 時由呼叫端提供比較可靠的開啟方式
        cancel = cancel or threading.Event()

        def pause(seconds: float) -> None:
            if cancel.wait(seconds):
                raise Cancelled("已停止")

        pause(0)
        if wake:
            log("喚醒電視")
            self.key("wake")
            pause(gap)
        if package:
            log(f"開啟 {package}，等待 {load:g} 秒")
            launch(package, restart=True)
            pause(load)
        for round_number in range(1, repeat + 1):
            if repeat > 1:
                log(f"第 {round_number}/{repeat} 次")
            for kind, value in parsed:
                pause(0)
                if kind == "wait":
                    log(f"等待 {value:g} 秒")
                    pause(value)
                elif kind == "open":
                    log(f"開啟 {value}")
                    launch(value, restart=False)
                    pause(gap)
                else:
                    log(f"按鍵 {value}")
                    self.key(value)
                    pause(gap)

    def run_slot(self, slot: dict, cancel: threading.Event | None = None,
                 log=lambda msg: None, load: float = 10, launcher=None) -> None:
        """執行一組巨集。要開 App（App 欄或 open:）時會先喚醒電視。"""
        parsed = parse_steps(slot["steps"])
        if not (slot["app"] or parsed):
            raise TVError(f"「{slot['name']}」還沒有內容")
        self.run_macro(slot["app"], slot["steps"], load, slot["gap"], cancel, log,
                       repeat=slot["repeat"], launcher=launcher,
                       wake=bool(slot["app"]) or any(kind == "open" for kind, _ in parsed))


class TV(MacroRunner):
    can_screenshot = True
    can_list_apps = True

    def __init__(self, host: str, adb: str | None = None):
        host = parse_host(host)
        self.serial = host if ":" in host else f"{host}:5555"
        self.adb = adb or find_adb()

    def _run(self, *args: str, timeout: float = 15) -> bytes:
        try:
            p = subprocess.run([self.adb, *args], capture_output=True, timeout=timeout,
                               creationflags=NO_WINDOW)
        except subprocess.TimeoutExpired:
            raise TVError("指令逾時，電視可能睡眠或離線") from None
        except OSError as e:
            raise TVError(f"無法執行 adb：{e}") from None
        if p.returncode != 0:
            msg = (p.stderr or p.stdout).decode(errors="replace").strip()
            raise TVError(msg or f"adb 失敗（代碼 {p.returncode}）")
        return p.stdout

    def _device(self, *args: str, timeout: float = 15) -> bytes:
        return self._run("-s", self.serial, *args, timeout=timeout)

    def shell(self, *args: str, timeout: float = 15) -> str:
        # adb 會把參數接成一行交給電視的 shell，所以逐一加引號
        command = " ".join(shlex.quote(a) for a in args)
        return self._device("shell", command, timeout=timeout).decode(errors="replace")

    def exec_out(self, *args: str, timeout: float = 15) -> bytes:
        """和 shell() 相同，但回傳原始位元組（讀二進位檔用）。"""
        return self._device("exec-out", " ".join(shlex.quote(a) for a in args),
                            timeout=timeout)

    def connect(self) -> None:
        # adb connect 失敗時也可能回傳 0，所以再用 get-state 確認
        out = self._run("connect", self.serial).decode(errors="replace").strip()
        try:
            state = self._device("get-state").decode().strip()
        except TVError as e:
            detail = f"{out}\n{e}"
            if "unauthorized" in detail or "authenticate" in detail:
                raise TVError("尚未授權：請在電視跳出的視窗選「一律允許」，再按一次連線") from None
            raise TVError(f"連線失敗：{detail}") from None
        if state != "device":
            raise TVError(f"電視狀態異常：{state}")

    def disconnect(self) -> None:
        self._run("disconnect", self.serial)

    def key(self, name: str) -> None:
        if name not in KEYS:
            raise TVError(f"不認識的按鍵：{name}")
        self.shell("input", "keyevent", str(KEYS[name]))

    def text(self, value: str) -> None:
        if not (value.isascii() and value.isprintable()):
            raise TVError("ADB 只能輸入英文、數字和半形符號（不支援中文）")
        self.shell("input", "text", value.replace(" ", "%s"))

    def screenshot(self) -> bytes:
        data = self._device("exec-out", "screencap", "-p", timeout=20)
        start = data.find(PNG_MAGIC)  # 部分裝置會在圖片前輸出警告文字
        if start < 0:
            raise TVError("截圖失敗：電視沒有回傳圖片")
        return data[start:]

    def packages(self) -> list[str]:
        out = self.shell("pm", "list", "packages", "-3")
        return sorted(l[8:].strip() for l in out.splitlines() if l.startswith("package:"))

    def launch(self, package: str, restart: bool = False) -> None:
        if not re.fullmatch(r"[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+", package):
            raise TVError("App 套件名稱格式錯誤")
        if restart:
            self.shell("am", "force-stop", package)
        # 電視 App 通常用 LEANBACK_LAUNCHER；側載的手機 App 用 LAUNCHER
        for category in ("android.intent.category.LEANBACK_LAUNCHER",
                         "android.intent.category.LAUNCHER"):
            try:
                out = self.shell("monkey", "-p", package, "-c", category, "1")
            except TVError as e:
                out = str(e)
            if "Events injected: 1" in out:
                return
        raise TVError(f"無法開啟 {package}（確認是否已安裝）")
