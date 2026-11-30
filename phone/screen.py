"""給手機用的電視截圖：透過 ADB 抓圖，縮小成 JPEG 再傳。需要電視開啟網路偵錯。"""
from __future__ import annotations

import io

from PIL import Image

from tv import TV, TVError

MAX_SIZE = (960, 960)
MAX_BYTES = 450_000  # 轉成 base64 後仍要小於中繼伺服器的單則訊息上限


def to_jpeg(png: bytes) -> bytes:
    try:
        image = Image.open(io.BytesIO(png)).convert("RGB")
    except (OSError, ValueError, Image.DecompressionBombError):
        raise TVError("截圖內容無法解析") from None
    image.thumbnail(MAX_SIZE)
    for quality in (65, 45, 25):
        out = io.BytesIO()
        image.save(out, "JPEG", quality=quality, optimize=True)
        if out.tell() <= MAX_BYTES:
            return out.getvalue()
    raise TVError("截圖太大，無法傳送")


class AdbScreen:
    """第一次抓圖時才連 ADB，沒開偵錯也不影響遙控功能。"""

    def __init__(self, address: str, factory=TV):
        self.address = address
        self.factory = factory
        self.tv = None

    def device(self):
        if self.tv is None:
            tv = self.factory(self.address)
            tv.connect()
            self.tv = tv
        return self.tv

    def _use(self, action):
        try:
            return action(self.device())
        except TVError:
            self.tv = None  # 下次重新連線
            raise

    def jpeg(self) -> bytes:
        return self._use(lambda tv: to_jpeg(tv.screenshot()))

    def packages(self) -> list[str]:
        return self._use(lambda tv: tv.packages())
