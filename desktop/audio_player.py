"""用電腦喇叭播放 16-bit 雙聲道 PCM。"""
from __future__ import annotations

from PySide6.QtCore import QObject, QTimer
from PySide6.QtMultimedia import QAudio, QAudioFormat, QAudioSink, QMediaDevices

from tv import TVError

MAX_BACKLOG = 0.25  # 秒；積太多就丟掉舊的，聲音才不會越落越後面


class Backlog:
    """還沒播出去的聲音。超過上限時丟掉最舊的部分。"""

    def __init__(self, limit: int):
        self.limit = limit - limit % 4
        self.data = bytearray()

    def add(self, chunk: bytes) -> None:
        self.data += chunk
        if (extra := len(self.data) - self.limit) > 0:
            del self.data[:extra + (-extra % 4)]

    def take(self, room: int) -> bytes:
        count = min(len(self.data), room - room % 4)
        count -= count % 4
        out = bytes(self.data[:count])
        del self.data[:count]
        return out


class AudioPlayer(QObject):
    def __init__(self, rate: int, parent: QObject | None = None):
        super().__init__(parent)
        form = QAudioFormat()
        form.setSampleRate(rate)
        form.setChannelCount(2)
        form.setSampleFormat(QAudioFormat.Int16)
        device = QMediaDevices.defaultAudioOutput()
        if device.isNull():
            raise TVError("電腦沒有可用的聲音輸出裝置")
        self.sink = QAudioSink(device, form, self)
        self.sink.setBufferSize(rate * 4 // 5)  # 0.2 秒
        self.output = self.sink.start()
        if self.output is None or self.sink.error() == QAudio.OpenError:
            raise TVError("無法開啟電腦的聲音輸出")
        self.backlog = Backlog(int(rate * 4 * MAX_BACKLOG))
        self.timer = QTimer(self)
        self.timer.timeout.connect(self._drain)
        self.timer.start(10)

    def write(self, chunk: bytes) -> None:
        self.backlog.add(chunk)
        self._drain()

    def _drain(self) -> None:
        if data := self.backlog.take(self.sink.bytesFree()):
            self.output.write(data)

    def close(self) -> None:
        self.timer.stop()
        self.sink.stop()
        self.deleteLater()
