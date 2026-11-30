"""5 組按鍵巨集的儲存與檢查。桌面介面和手機代理程式共用同一個檔案。"""
from __future__ import annotations

import json
import os
import tempfile
from pathlib import Path

from tv import TVError, parse_steps

SLOTS = 5
MAX_TOTAL = 1000  # 展開後的步驟數上限，避免打錯次數讓電視一直跑
DEFAULT_PATH = Path.home() / ".mytvControl" / "macros.json"


def default_slot(index: int) -> dict:
    return {"name": f"巨集 {index + 1}", "app": "", "steps": "", "repeat": 1, "gap": 1.0}


def clean_slot(index: int, raw) -> dict:
    """檢查並整理一組巨集；內容不合法時丟出 TVError。"""
    if not isinstance(raw, dict):
        raise TVError("巨集格式錯誤")
    slot = default_slot(index)
    for field, limit in (("name", 30), ("app", 300), ("steps", 1000)):
        value = raw.get(field, "")
        if not isinstance(value, str) or len(value) > limit:
            raise TVError(f"巨集欄位 {field} 格式錯誤或太長")
        if value.strip():
            slot[field] = value.strip()
    if any(c.isspace() for c in slot["app"]):
        raise TVError("App 欄位不能有空白")
    try:
        repeat = float(raw.get("repeat", 1))
        gap = float(raw.get("gap", 1.0))
    except (TypeError, ValueError):
        raise TVError("次數和間隔要是數字") from None
    if not (1 <= repeat <= 99 and repeat == int(repeat)):
        raise TVError("重複次數需為 1–99")
    if not 0.1 <= gap <= 30:
        raise TVError("按鍵間隔需為 0.1–30 秒")
    slot["repeat"], slot["gap"] = int(repeat), gap
    if len(parse_steps(slot["steps"])) * slot["repeat"] > MAX_TOTAL:
        raise TVError(f"步驟乘上重複次數不能超過 {MAX_TOTAL}")
    return slot


def load(path: Path = DEFAULT_PATH) -> list[dict]:
    """讀取 5 組巨集；檔案不存在或某一組壞掉時，用空白巨集代替。"""
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        data = []
    if not isinstance(data, list):
        data = []
    slots = []
    for index in range(SLOTS):
        try:
            slots.append(clean_slot(index, data[index]))
        except (IndexError, TVError):
            slots.append(default_slot(index))
    return slots


def save_slot(index: int, raw: dict, path: Path = DEFAULT_PATH) -> list[dict]:
    """只改其中一組：先重讀檔案，才不會蓋掉另一邊剛改的其他組。"""
    if type(index) is not int or not 0 <= index < SLOTS:
        raise TVError("巨集編號錯誤")
    slot = clean_slot(index, raw)
    path = Path(path)
    slots = load(path)
    slots[index] = slot
    try:
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        fd, temp = tempfile.mkstemp(dir=path.parent, suffix=".tmp")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(slots, f, ensure_ascii=False, indent=2)
        os.replace(temp, path)  # 一次換掉，避免寫到一半被讀到
    except OSError as e:
        raise TVError(f"巨集儲存失敗：{e}") from None
    return slots
