"""透過 ADB 讀取電視 App 的名稱和圖示。

不下載整個 APK：用電視內建的 unzip 只取出需要的幾個檔案，結果快取在家目錄。
"""
from __future__ import annotations

import io
import json
import logging
import re
import shlex
import zipfile
from pathlib import Path

from tv import TVError

CACHE_DIR = Path.home() / ".mytvControl" / "icons"
MAX_TABLE = 40 * 1024 * 1024  # resources.arsc 上限
MAX_IMAGE = 3 * 1024 * 1024
ATTRIBUTES = ("icon", "roundIcon", "banner")  # 依序嘗試；banner 是橫幅圖，當最後備案
# 螢幕密度越高圖越清楚
DENSITIES = ("xxxhdpi", "xxhdpi", "xhdpi", "tvdpi", "hdpi", "mdpi", "ldpi")


def parse_info(manifest: bytes, table: bytes) -> tuple[str, dict[str, int]]:
    """回傳 (App 名稱, {屬性: 資源編號})。"""
    from pyaxmlparser import APK

    logging.getLogger("pyaxmlparser").setLevel(logging.CRITICAL)
    package = io.BytesIO()
    with zipfile.ZipFile(package, "w") as z:  # 解析套件需要一個 APK，拼一個最小的給它
        z.writestr("AndroidManifest.xml", manifest)
        z.writestr("resources.arsc", table)
    apk = APK(package.getvalue(), raw=True)
    ids = {}
    for name in ATTRIBUTES:
        value = apk.get_attribute_value("application", name)
        if value and re.fullmatch(r"@[0-9A-Fa-f]{1,8}", value):
            ids[name] = int(value[1:], 16)
    try:
        label = apk.application or ""
    except Exception:  # 名稱解析失敗不影響圖示
        label = ""
    return label, ids


def resolve_files(table: bytes, resource_id: int) -> list[str]:
    from pyaxmlparser.arscparser import ARSCParser

    try:
        return [name for _config, name in ARSCParser(table).get_resolved_res_configs(resource_id)]
    except Exception:  # 這份資源表沒有這個編號
        return []


def best_image(files: list[str]) -> str | None:
    """挑最清楚的點陣圖；XML 向量圖示無法直接顯示。"""
    def rank(name: str) -> int:
        folder = name.rsplit("/", 1)[0]
        return next((i for i, d in enumerate(DENSITIES)
                     if re.search(rf"-{d}(-|$)", folder)), len(DENSITIES))

    images = [f for f in files
              if f.lower().endswith((".png", ".webp", ".jpg", ".jpeg"))
              # unzip 會把這些字元當萬用字元；開頭是 - 會被當成參數
              and not f.startswith("-") and not any(c in f for c in "*?[]\\")]
    return min(images, key=rank) if images else None


def is_image(data: bytes) -> bool:
    return (data.startswith((b"\x89PNG\r\n\x1a\n", b"\xff\xd8\xff"))
            or (data[:4] == b"RIFF" and data[8:12] == b"WEBP"))


class IconLoader:
    def __init__(self, tv, cache_dir: Path = CACHE_DIR):
        self.tv = tv  # 需要 ADB 的 TV 物件
        self.cache_dir = Path(cache_dir)

    def _paths(self, package: str) -> list[str]:
        out = self.tv.shell("pm", "path", package)
        paths = [line.strip()[8:] for line in out.splitlines()
                 if line.strip().startswith("package:")]
        if not paths:
            raise TVError(f"找不到 {package} 的安裝檔")
        paths.sort(key=lambda p: not p.endswith("/base.apk"))  # base 排最前面
        return paths

    def _entry(self, apk: str, name: str, limit: int) -> bytes:
        data = self.tv.exec_out("unzip", "-p", apk, name, timeout=60)
        if len(data) > limit:
            raise TVError("安裝檔內容過大，略過")
        return data

    def _cached(self, package: str, key: str):
        try:
            info = json.loads((self.cache_dir / f"{package}.json").read_text("utf-8"))
            if info["apk"] != key:  # App 更新後路徑會變，要重新讀取
                return None
            image = (self.cache_dir / f"{package}.img").read_bytes() if info["icon"] else b""
            return info["label"], image
        except (OSError, ValueError, KeyError, TypeError):
            return None

    def _save(self, package: str, key: str, label: str, image: bytes) -> None:
        try:
            self.cache_dir.mkdir(parents=True, exist_ok=True)
            if image:
                (self.cache_dir / f"{package}.img").write_bytes(image)
            (self.cache_dir / f"{package}.json").write_text(
                json.dumps({"apk": key, "label": label, "icon": bool(image)},
                           ensure_ascii=False), "utf-8")
        except OSError:
            pass  # 快取寫不進去只是下次重讀

    def load(self, package: str) -> tuple[str, bytes]:
        """回傳 (App 名稱, 圖片內容)；沒有可用圖片時圖片是空的。"""
        if not re.fullmatch(r"[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+", package):
            raise TVError("App 套件名稱格式錯誤")
        paths = self._paths(package)
        cached = self._cached(package, paths[0])
        if cached is not None:
            return cached
        tables = {paths[0]: self._entry(paths[0], "resources.arsc", MAX_TABLE)}
        try:
            label, ids = parse_info(
                self._entry(paths[0], "AndroidManifest.xml", MAX_TABLE), tables[paths[0]])
        except TVError:
            raise
        except Exception as e:
            raise TVError(f"無法解析 {package}：{e}") from None
        image = self._find_image(paths, tables, ids)
        self._save(package, paths[0], label, image)
        return label, image

    def _find_image(self, paths, tables, ids) -> bytes:
        for attribute in ATTRIBUTES:
            if attribute not in ids:
                continue
            for apk in paths:  # 有些 App 的圖放在分割安裝檔（split APK）
                if apk not in tables:
                    if "split_config" in apk and not apk.endswith("dpi.apk"):
                        continue  # 語言、CPU 分割檔不會有圖示
                    tables[apk] = self._entry(apk, "resources.arsc", MAX_TABLE)
                name = best_image(resolve_files(tables[apk], ids[attribute]))
                if name:
                    data = self._entry(apk, name, MAX_IMAGE)
                    if is_image(data):
                        return data
        return b""
