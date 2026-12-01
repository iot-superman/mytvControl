"""電視即時聲音：電視上的「tv 聲音傳送」小程式 -> adb forward -> PCM 資料（不依賴 Qt）。

需要 Android 10 以上。小程式只能擷取允許被擷取的 App；第一次要在電視上按「允許」。
"""
from __future__ import annotations

import re
import socket
import struct
import sys
import threading
import time
from array import array
from pathlib import Path

from tv import TVError

PACKAGE = "com.mytvcontrol.tvaudio"
ACTIVITY = f"{PACKAGE}/.MainActivity"
SOCKET_NAME = "mytvaudio"
REQUIRED_VERSION = 2  # Android/tvaudio 的 versionCode；電視上比這舊就要更新
CONSENT_TIMEOUT = 90.0  # 等使用者在電視上按「允許」
SILENCE_TIMEOUT = 15.0  # 服務會持續送資料（沒聲音時送靜音），太久沒收到代表斷了
APK_NAME = "tvaudio-debug.apk"  # 只用來裝到自己的電視，debug 簽章就夠


def find_apk() -> Path | None:
    root = Path(__file__).resolve().parent.parent
    candidates = [
        Path(getattr(sys, "_MEIPASS", root)) / APK_NAME,  # 打包版隨附
        root / "Android" / "tvaudio" / "build" / "outputs" / "apk" / "debug" / APK_NAME,
    ]
    return next((p for p in candidates if p.is_file()), None)


def installed_version(tv) -> int | None:
    """電視上小程式的版本；沒安裝回傳 None。"""
    out = tv.shell("sh", "-c", f"dumpsys package {PACKAGE} | grep versionCode= || true")
    found = re.search(r"versionCode=(\d+)", out)
    return int(found.group(1)) if found else None


def installed(tv) -> bool:
    """電視上有沒有夠新的小程式。"""
    version = installed_version(tv)
    return version is not None and version >= REQUIRED_VERSION


def install(tv) -> None:
    sdk = tv.shell("getprop", "ro.build.version.sdk").strip()
    if sdk.isdigit() and int(sdk) < 29:
        raise TVError("即時聲音需要 Android 10 以上的電視")
    apk = find_apk()
    if apk is None:
        raise TVError("找不到 tvaudio.apk。請先建置：cd Android && ./gradlew :tvaudio:assembleDebug")
    try:
        out = tv._device("install", "-r", str(apk), timeout=180).decode(errors="replace")
    except TVError as e:
        out = str(e)
    if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in out:
        raise TVError("電視上的舊版簽章不同，請先在電視的應用程式設定解除安裝「tv 聲音傳送」")
    if "Success" not in out:
        raise TVError(f"安裝失敗：{out.strip()}")


class AudioStream:
    """背景接收電視聲音。

    on_status(訊息)、on_start(取樣率)、on_data(16-bit 雙聲道 PCM)、on_error(訊息)
    都在背景執行緒呼叫。on_error 之後串流結束。
    """

    def __init__(self, tv, on_status, on_start, on_data, on_error):
        self.tv = tv
        self.on_status, self.on_start = on_status, on_start
        self.on_data, self.on_error = on_data, on_error
        self.stopped = threading.Event()
        self.lock = threading.Lock()
        self.sock: socket.socket | None = None
        self.thread = threading.Thread(target=self._run, name="tv-audio", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self, wait: float = 0) -> None:
        self.stopped.set()
        with self.lock:
            if self.sock is not None:
                try:
                    self.sock.shutdown(socket.SHUT_RDWR)  # 讓讀取中的執行緒立刻結束
                except OSError:
                    pass
        if wait and self.thread.is_alive():
            self.thread.join(wait)

    def _run(self) -> None:
        port = None
        try:
            out = self.tv._device("forward", "tcp:0", f"localabstract:{SOCKET_NAME}")
            try:
                port = int(out.decode().strip())
            except ValueError:
                raise TVError("adb 無法建立聲音通道") from None
            self._listen(port)
        except Exception as e:
            if not self.stopped.is_set():
                self.on_error(str(e))
        finally:
            if port is not None:
                try:
                    self.tv._device("forward", "--remove", f"tcp:{port}")
                except TVError:
                    pass

    def _listen(self, port: int) -> None:
        deadline = time.monotonic() + CONSENT_TIMEOUT
        asked = False
        while not self.stopped.is_set():
            connection = self._connect(port)
            if connection is not None:
                with connection:
                    header = self._read_header(connection)
                    if header is not None:
                        self._receive(connection, header)
                        return
            if self.stopped.is_set():
                return
            if not asked:  # 小程式還沒在傳送：打開它，讓使用者在電視上同意
                self.tv.shell("am", "start", "-n", ACTIVITY)
                self.on_status("請看電視畫面，按「允許／立即開始」（可以用這裡的遙控按鍵操作）")
                asked = True
            if time.monotonic() > deadline:
                raise TVError("等不到電視同意傳送聲音")
            self.stopped.wait(1)

    def _connect(self, port: int) -> socket.socket | None:
        with self.lock:
            if self.stopped.is_set():
                return None
            try:
                self.sock = socket.create_connection(("127.0.0.1", port), timeout=5)
            except OSError:
                return None
            return self.sock

    @staticmethod
    def _read_header(connection) -> int | None:
        """回傳取樣率；電視端沒在傳送時 adb 會直接關掉連線。"""
        header = b""
        try:
            while len(header) < 8:
                chunk = connection.recv(8 - len(header))
                if not chunk:
                    return None
                header += chunk
        except OSError:
            return None
        if header[:4] == b"MTAF":
            limit = struct.unpack(">I", header[4:])[0]
            raise TVError(f"電視聲音已經有 {limit} 台裝置在收聽，請先關掉其中一台")
        if header[:4] != b"MTA1":
            raise TVError("聲音資料格式不符，請重新安裝電視上的「tv 聲音傳送」")
        rate = struct.unpack(">I", header[4:])[0]
        if not 8000 <= rate <= 192000:
            raise TVError("聲音取樣率不正確")
        return rate

    def _receive(self, connection, rate: int) -> None:
        connection.settimeout(SILENCE_TIMEOUT)
        self.on_start(rate)
        rest = b""
        while not self.stopped.is_set():
            try:
                chunk = connection.recv(16384)
            except OSError:
                chunk = b""
            if not chunk:
                if not self.stopped.is_set():
                    raise TVError("電視停止傳送聲音")
                return
            data = rest + chunk
            whole = len(data) - len(data) % 4  # 一個取樣點是 4 位元組，不能切開
            rest = data[whole:]
            if whole:
                self.on_data(data[:whole])


def probe(tv, on_status, cancel: threading.Event, factory=None, seconds: float = 2.0) -> int:
    """收一小段聲音確認整條路是通的，回傳最大音量（0 代表只收到靜音）。不播放。"""
    data = bytearray()
    rates: list[int] = []
    errors: list[str] = []
    stream = (factory or AudioStream)(tv, on_status, rates.append, data.extend, errors.append)
    stream.start()
    try:
        # 等同意的時間由 AudioStream 控制；這裡只等結果或取消
        while not errors and not (rates and len(data) >= rates[0] * 4 * seconds):
            if cancel.wait(0.1):
                raise TVError("已取消")
    finally:
        stream.stop(wait=5)
    if errors:
        raise TVError(errors[0])
    samples = array("h", bytes(data[:len(data) - len(data) % 2]))
    if sys.byteorder == "big":
        samples.byteswap()
    return max(map(abs, samples), default=0)
