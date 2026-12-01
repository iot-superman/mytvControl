"""電視即時影像：adb screenrecord 的 H.264 串流 -> 解碼成一格格畫面（不依賴 Qt）。

screenrecord 只讀取畫面，不會送按鍵給電視。解碼需要 PyAV。
"""
from __future__ import annotations

import queue
import subprocess
import threading
import time

from tv import NO_WINDOW, TVError

WIDTH, HEIGHT, BIT_RATE = 960, 540, 2_000_000
FIRST_FRAME_TIMEOUT = 15.0  # 第一格遲遲不來就放棄，讓介面改用定時截圖
SILENCE_TIMEOUT = 40.0      # 這麼久沒資料就重開一條，順便當作斷線的保險
FLUSH_AFTER = 0.06          # 傳輸停頓代表這一格已經送完


class NalSplitter:
    """把 H.264 Annex B 位元組流切成一個個 NAL 單元（輸出一律帶 4 位元組起始碼）。

    畫面靜止時不會有下一個起始碼可以當結尾，所以停頓時要呼叫 flush()，
    否則最後一格（按鍵後的新畫面）會一直卡在暫存裡。
    """

    def __init__(self):
        self.data = bytearray()
        self.start = -1  # 目前 NAL 內容的開頭；-1 代表還沒看到起始碼
        self.scanned = 0

    def feed(self, chunk: bytes) -> list[bytes]:
        self.data += chunk
        nals = []
        position = max(self.scanned - 2, 0)  # 起始碼可能剛好跨在兩段中間
        while (found := self.data.find(b"\x00\x00\x01", position)) >= 0:
            if self.start >= 0:
                self._emit(found, nals)
            self.start = position = found + 3
        self.scanned = len(self.data)
        drop = self.start - 3 if self.start >= 0 else len(self.data) - 2
        if drop > 0:
            del self.data[:drop]
            self.scanned -= drop
            if self.start >= 0:
                self.start -= drop
        return nals

    def flush(self) -> list[bytes]:
        nals: list[bytes] = []
        if 0 <= self.start < len(self.data):
            self._emit(len(self.data), nals)
            self.data.clear()
            self.start, self.scanned = -1, 0
        return nals

    def _emit(self, end: int, nals: list[bytes]) -> None:
        body = self.data[self.start:end].rstrip(b"\x00")  # 4 位元組起始碼多出的 0
        if body:
            nals.append(b"\x00\x00\x00\x01" + bytes(body))


class H264Decoder:
    """一次餵一個 NAL，回傳解出來的畫面 (寬, 高, RGB24 位元組)。"""

    def __init__(self):
        try:
            import av
        except ImportError:
            raise TVError("缺少影像解碼元件 av，請重新安裝 requirements.txt") from None
        self.av = av
        self.codec = av.CodecContext.create("h264", "r")
        self.codec.thread_count = 1  # 多執行緒解碼會讓畫面晚好幾格才出來
        self.codec.flags |= av.codec.context.Flags.low_delay
        self.header = b""  # SPS/PPS 要和下一張畫面一起送進解碼器

    def decode(self, nal: bytes) -> list[tuple[int, int, bytes]]:
        kind = nal[4] & 0x1F
        if kind not in (1, 5):
            if kind in (7, 8):
                self.header += nal
            return []
        data, self.header = self.header + nal, b""
        try:
            frames = self.codec.decode(self.av.Packet(data))
        except self.av.FFmpegError:
            return []  # 個別壞掉的資料略過，下一張關鍵畫面會恢復
        return [self._rgb(frame) for frame in frames]

    @staticmethod
    def _rgb(frame) -> tuple[int, int, bytes]:
        plane = (rgb := frame.reformat(format="rgb24")).planes[0]
        row, raw = rgb.width * 3, bytes(plane)
        if plane.line_size != row:  # 每一行後面可能有對齊用的空位
            raw = b"".join(raw[y:y + row] for y in range(0, plane.line_size * rgb.height,
                                                        plane.line_size))
        return rgb.width, rgb.height, raw


class VideoStream:
    """在背景執行緒播放電視畫面。

    on_frame(寬, 高, RGB24) 和 on_error(訊息) 都在背景執行緒呼叫；
    stop() 之後不會再有新的串流。on_error 只會呼叫一次，之後串流結束。
    """

    def __init__(self, tv, on_frame, on_error):
        self.command = [tv.adb, "-s", tv.serial, "exec-out",
                        f"screenrecord --output-format=h264 --size {WIDTH}x{HEIGHT} "
                        f"--bit-rate {BIT_RATE} --time-limit 180 -"]
        self.on_frame, self.on_error = on_frame, on_error
        self.stopped = threading.Event()
        self.process: subprocess.Popen | None = None
        self.lock = threading.Lock()
        self.thread = threading.Thread(target=self._run, name="tv-video", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self, wait: float = 0) -> None:
        self.stopped.set()
        self._kill()  # 讓讀取中的執行緒立刻結束，電視端的 screenrecord 也會跟著停
        if wait and self.thread.is_alive():
            self.thread.join(wait)

    def _kill(self) -> None:
        with self.lock:
            if self.process is not None and self.process.poll() is None:
                self.process.kill()

    def _run(self) -> None:
        try:
            # screenrecord 每次最多錄 3 分鐘，結束就再開一次（新串流馬上送最新畫面）
            while not self.stopped.is_set():
                if not self._play_once() and not self.stopped.is_set():
                    raise TVError("電視沒有送出影像")
        except Exception as e:  # 任何失敗都要讓介面改用定時截圖
            if not self.stopped.is_set():
                self.on_error(str(e))

    def _play_once(self) -> bool:
        decoder = H264Decoder()
        splitter = NalSplitter()
        with self.lock:
            if self.stopped.is_set():
                return False
            try:
                process = self.process = subprocess.Popen(
                    self.command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                    bufsize=0, creationflags=NO_WINDOW)
            except OSError as e:
                raise TVError(f"無法執行 adb：{e}") from None
        chunks: queue.Queue[bytes] = queue.Queue(256)

        def read():
            try:
                while chunk := process.stdout.read(65536):
                    chunks.put(chunk, timeout=5)
            except (OSError, ValueError, queue.Full):
                pass
            finally:
                try:
                    chunks.put(b"", timeout=1)
                except queue.Full:
                    pass

        reader = threading.Thread(target=read, name="tv-stream-reader", daemon=True)
        reader.start()
        rendered = pending = False
        started = last_data = time.monotonic()

        def show(nals):
            nonlocal rendered
            for nal in nals:
                for frame in decoder.decode(nal):
                    if self.stopped.is_set():
                        return
                    rendered = True
                    self.on_frame(*frame)

        try:
            while not self.stopped.is_set():
                try:
                    chunk = chunks.get(timeout=FLUSH_AFTER if pending else 0.2)
                except queue.Empty:
                    if pending:
                        show(splitter.flush())
                        pending = False
                    chunk = None
                now = time.monotonic()
                if chunk == b"":
                    show(splitter.flush())
                    break
                if chunk:
                    last_data, pending = now, True
                    show(splitter.feed(chunk))
                if not rendered and now - started > FIRST_FRAME_TIMEOUT:
                    break
                if now - last_data > SILENCE_TIMEOUT:
                    break
        finally:
            self._kill()
            process.wait()
            reader.join(6)
            process.stdout.close()
        return rendered
