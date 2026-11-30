#!/usr/bin/env python3
"""自我測試：用模擬的 adb，不會碰到真的電視，也不會改到你的設定。

執行：.venv/bin/python selftest.py
"""
import asyncio
import base64
import io
import os
import subprocess
import sys
import tempfile
import threading
import time
import traceback
from pathlib import Path

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PySide6.QtCore import QBuffer, QByteArray, QSettings, Qt, QThread
from PySide6.QtGui import QColor, QImage
from PySide6.QtTest import QTest
from PySide6.QtWidgets import QApplication

ROOT = Path(__file__).resolve().parent
for folder in ("common", "desktop", "phone", "phone/web"):
    sys.path.insert(0, str(ROOT / folder))

import agent
import app_icons
import discover
import macros
import setup_wizard
import remote_tv
import screen
import tv
import tv_gui

import aiohttp
from aiohttp import web
from PIL import Image
import server

FAKE_ADB = '''
import os, sys
a = sys.argv[1:]
d = os.path.dirname(os.path.abspath(__file__))
flag = lambda name: os.path.exists(os.path.join(d, name))
with open(os.path.join(d, "calls.log"), "a") as f:
    f.write(" | ".join(a) + "\\n")
if a[0] == "connect":
    print("connected"); sys.exit()
if a[0] == "disconnect":
    sys.exit()
if flag("offline"):
    print("error: device offline", file=sys.stderr); sys.exit(1)
if "get-state" in a:
    if flag("unauth"):
        print("error: device unauthorized.", file=sys.stderr); sys.exit(1)
    print("device"); sys.exit()
if "screencap" in a:
    with open(os.path.join(d, "frame.png"), "rb") as f:
        sys.stdout.buffer.write(b"WARNING: multiple displays\\n" + f.read())
    sys.exit()
c = a[-1]
if c.startswith("pm list"):
    print("package:com.example.other\\npackage:com.example.live")
elif c.startswith("monkey"):
    print("No activities found" if "not.installed" in c else "Events injected: 1")
'''

app = QApplication.instance() or QApplication([])
tmp = Path(tempfile.mkdtemp(prefix="tvtest_"))
fake = tmp / "adb"
fake.write_text(f"#!{sys.executable}\n{FAKE_ADB}")
fake.chmod(0o755)
os.environ["ADB"] = str(fake)
tv.ADB_PATH_FILE = tmp / "adb_path"  # 不讀寫使用者真正的設定
if os.name == "nt":  # Windows 不能直接執行腳本，改由 Python 啟動假的 adb
    real_run = subprocess.run

    def run_fake(command, *args, **kwargs):
        if command[0] == str(fake):
            command = [sys.executable, *command]
        return real_run(command, *args, **kwargs)

    subprocess.run = run_fake
frame = QImage(1280, 720, QImage.Format_RGB32)
frame.fill(QColor("#246"))
frame.save(str(tmp / "frame.png"))


def calls():
    log = tmp / "calls.log"
    return log.read_text().splitlines() if log.exists() else []


def keycodes():
    return [int(c.split()[-1]) for c in calls() if "input keyevent" in c]


def reset():
    (tmp / "calls.log").write_text("")


def expect_error(fn, text=""):
    try:
        fn()
    except tv.TVError as e:
        assert text in str(e), f"錯誤訊息不符：{e}"
        return
    raise AssertionError("應該要出錯卻沒有")


def wait_until(cond, timeout=10):
    end = time.time() + timeout
    while time.time() < end:
        app.processEvents()
        if cond():
            return
        time.sleep(0.01)
    raise AssertionError("等待逾時")


class FakeIconLoader:
    def __init__(self, adb, cache_dir):
        pass

    def load(self, package):
        if package.endswith("other"):
            raise tv.TVError("讀不到")
        picture = QImage(48, 48, QImage.Format_RGB32)
        picture.fill(QColor("#f60"))
        data = QByteArray()
        buffer = QBuffer(data)
        buffer.open(QBuffer.WriteOnly)
        picture.save(buffer, "PNG")
        return "直播 App", bytes(data)


def new_window():
    settings = QSettings(str(tmp / "settings.ini"), QSettings.IniFormat)
    w = tv_gui.MainWindow(settings, macro_path=tmp / "macros.json",
                          icon_cache=tmp / "icons")
    w.icon_loader = FakeIconLoader
    w.mode.setCurrentIndex(w.mode.findData("adb"))
    return w


def connected_window():
    w = new_window()
    w.host.setText("192.0.2.1")
    w.toggle_connection()
    wait_until(lambda: w.tv is not None and w.screen.png and not w.shot_busy)
    reset()
    return w


# ---------- 核心 ----------
def test_parse_steps():
    assert tv.parse_steps("Enter, down*2 wait:1.5") == [
        ("key", "enter"), ("key", "down"), ("key", "down"), ("wait", 1.5)]
    assert tv.parse_steps("enter，down") == [("key", "enter"), ("key", "down")]
    assert tv.parse_steps("") == []
    for bad in ("entr", "wait:x", "wait:-1", "wait:nan", "wait:inf",
                "down*0", "down*51", "down*", "down*x", "down*²"):
        expect_error(lambda: tv.parse_steps(bad))


def test_open_step():
    assert tv.parse_steps("OPEN:com.cloudmosa.puffinTV Wait:8 ENTER") == [
        ("open", "com.cloudmosa.puffinTV"), ("wait", 8.0), ("key", "enter")]
    assert tv.parse_steps("open:https://example.com/live")[0][1] == "https://example.com/live"
    for bad in ("open:", "open:abc", "open:com.x;reboot", "open:$(x).y", "open:com.x*3"):
        expect_error(lambda: tv.parse_steps(bad))
    fake = FakeTV()
    fake.run_slot({**macros.default_slot(0), "gap": 0,
                   "steps": "open:com.greenhill.taiwan_news_yt down"})
    assert fake.sent == ["wake", "launch:com.greenhill.taiwan_news_yt", "down"], fake.sent
    reset()  # ADB 模式：用 monkey 開啟，且不強制關閉 App
    tv.TV("192.0.2.1").run_slot({**macros.default_slot(0), "gap": 0,
                                  "steps": "open:com.example.live"})
    assert any("monkey -p com.example.live" in c for c in calls())
    assert not any("force-stop" in c for c in calls())
    used = []
    fake.sent.clear()
    fake.run_slot({**macros.default_slot(0), "gap": 0, "steps": "open:com.a.b"},
                  launcher=lambda target, restart=False: used.append(target))
    assert used == ["com.a.b"] and fake.sent == ["wake"]


def test_gui_insert_open_app():
    (tmp / "macros.json").unlink(missing_ok=True)
    w = connected_window()
    w.load_apps()
    wait_until(lambda: "圖示讀取完成" in w.logbox.toPlainText())
    assert w.insert_app.count() == 2
    w.insert_app.setCurrentIndex(w.insert_app.findText("com.example.live"))
    w.insert_slot.setCurrentIndex(2)
    w.insert_open()
    assert w.rows[2]["steps"].text() == "open:com.example.live wait:8"
    assert macros.load(tmp / "macros.json")[2]["steps"] == "open:com.example.live wait:8"
    w.insert_app.setEditText("亂打")
    w.insert_open()
    assert w.rows[2]["steps"].text() == "open:com.example.live wait:8"
    w.rows[2]["gap"].setValue(0.1)
    w.rows[2]["steps"].setText("open:com.example.live")
    reset()
    w.run_slot(2)
    wait_until(lambda: w.cancel is None and not w.shot_busy)
    assert any("monkey -p com.example.live" in c for c in calls())
    w.close()


def test_host_validation():
    assert tv.TV(" 192.0.2.1 ").serial == "192.0.2.1:5555"
    assert tv.TV("192.0.2.1:37099").serial == "192.0.2.1:37099"
    for bad in ("", "a b", "1.2.3.4;ls", "-s", "1.2.3.4:abc"):
        expect_error(lambda: tv.TV(bad))


def test_adb_commands():
    t = tv.TV("192.0.2.1")
    reset()
    assert t.screenshot().startswith(tv.PNG_MAGIC)
    assert t.packages() == ["com.example.live", "com.example.other"]
    t.text("a b;rm")
    assert calls()[-1].endswith("input text 'a%sb;rm'")
    expect_error(lambda: t.text("中文"))
    expect_error(lambda: t.launch("bad name; reboot"), "格式")
    expect_error(lambda: t.launch("not.installed.app"), "無法開啟")


def test_macro_order():
    reset()
    tv.TV("192.0.2.1").run_macro("com.example.live", "enter down enter", load=0, gap=0)
    joined = calls()
    assert keycodes() == [224, 23, 20, 23], keycodes()
    assert "force-stop" in joined[1] and "monkey" in joined[2], joined


def test_macro_typo_sends_nothing():
    reset()
    expect_error(lambda: tv.TV("192.0.2.1").run_macro("", "enter entr", gap=0))
    assert calls() == []


def test_macro_cancel():
    cancel = threading.Event()
    threading.Timer(0.5, cancel.set).start()
    start = time.time()
    expect_error(lambda: tv.TV("192.0.2.1").run_macro(
        "", "wait:30 enter", gap=0, cancel=cancel), "已停止")
    assert time.time() - start < 3


# ---------- 介面 ----------
def test_gui_unauthorized_then_connect():
    flag = tmp / "unauth"
    flag.touch()
    w = new_window()
    w.host.setText("192.0.2.1")
    w.toggle_connection()
    wait_until(lambda: "尚未授權" in w.logbox.toPlainText() and w.connect_btn.isEnabled())
    assert w.tv is None and not w.remote.isEnabled() and w.host.isEnabled()
    flag.unlink()
    w.toggle_connection()
    wait_until(lambda: w.tv is not None and w.screen.png and not w.shot_busy)
    assert w.remote.isEnabled() and w.save_btn.isEnabled()
    w.toggle_connection()
    assert w.tv is None and not w.remote.isEnabled() and not w.screen.png
    wait_until(lambda: not w.tasks)
    w.close()


def test_gui_buttons():
    w = connected_window()
    buttons = {b.text(): b for b in w.remote.findChildren(tv_gui.QPushButton)}
    for label, code in (("▲", 19), ("▼", 20), ("◀", 21), ("▶", 22), ("OK", 23),
                        ("↩ 返回", 4), ("⌂ 首頁", 3), ("音量 +", 24), ("⏻ 電源", 26)):
        reset()
        buttons[label].click()
        wait_until(lambda: w.pending_keys == 0)
        assert keycodes() == [code], (label, keycodes())
    w.close()


def test_gui_keyboard():
    w = connected_window()
    w.show()
    w.activateWindow()
    w.screen.setFocus()
    app.processEvents()
    for key, code in ((Qt.Key_Up, 19), (Qt.Key_Return, 23), (Qt.Key_Escape, 4), (Qt.Key_H, 3)):
        reset()
        QTest.keyClick(w.screen, key)
        wait_until(lambda: w.pending_keys == 0 and keycodes())
        assert keycodes() == [code], keycodes()
    reset()
    w.text_input.setFocus()
    QTest.keyClick(w.text_input, Qt.Key_H)  # 打字時不能送到電視
    QTest.qWait(200)
    assert keycodes() == [] and w.text_input.text() == "h"
    w.close()


def test_gui_key_queue_limit():
    w = connected_window()
    for _ in range(20):
        w.send_key("down")
    wait_until(lambda: w.pending_keys == 0)
    assert len(keycodes()) == 3, len(keycodes())
    w.close()


def test_gui_macro_and_stop():
    w = connected_window()
    main_thread = []
    original = w._update_enabled

    def spy():
        main_thread.append(QThread.currentThread() == app.thread())
        original()

    w._update_enabled = spy
    w.steps.setText("enter down*2")
    w.load_wait.setValue(0)
    w.gap.setValue(0.1)
    w.run_macro()
    assert not w.remote.isEnabled() and w.stop_btn.isEnabled()
    wait_until(lambda: w.cancel is None and not w.shot_busy)
    assert keycodes() == [224, 23, 20, 20] and "腳本完成" in w.logbox.toPlainText()
    reset()
    w.steps.setText("wait:30 enter")
    w.run_macro()
    QTest.qWait(500)
    w.stop_macro()
    wait_until(lambda: w.cancel is None and not w.shot_busy, timeout=3)
    assert keycodes() == [224] and w.remote.isEnabled()
    assert main_thread and all(main_thread), "回呼沒有回到主執行緒"
    w.close()


def test_gui_presets_persist():
    w = connected_window()
    w.load_apps()
    wait_until(lambda: w.package.count() == 2)
    w.package.setEditText("com.example.live")
    w.steps.setText("enter down enter")
    w.load_wait.setValue(7)
    w.save_preset("看直播")
    w.close()
    again = new_window()
    again.package.setEditText("")
    again.steps.setText("")
    again.presets.setCurrentIndex(again.presets.findText("看直播"))
    again.apply_preset()
    assert again.package.currentText() == "com.example.live"
    assert again.steps.text() == "enter down enter" and again.load_wait.value() == 7
    again.delete_preset()
    assert again.presets.count() == 0
    again.close()


def test_gui_auto_refresh_default_and_remembered():
    settings = QSettings(str(tmp / "settings.ini"), QSettings.IniFormat)
    settings.remove("auto_shot")
    w = connected_window()
    assert w.auto.isChecked() and w.refresh_timer.isActive()  # 預設開啟
    w.auto.click()  # 使用者手動關掉
    assert not w.auto.isChecked() and not w.refresh_timer.isActive()
    w.close()
    again = connected_window()
    assert not again.auto.isChecked()  # 記住選擇
    again.auto.click()
    wait_until(lambda: not again.shot_busy)
    flag = tmp / "offline"
    flag.touch()
    try:
        again.grab()
        wait_until(lambda: not again.auto.isChecked())  # 失敗自動停止，但不改偏好
    finally:
        flag.unlink()
    assert again.settings.value("auto_shot") == "on"
    again.close()


def test_gui_offline_stops_auto_refresh():
    w = connected_window()
    w.interval.setValue(0.5)
    w.auto.setChecked(True)
    flag = tmp / "offline"
    flag.touch()
    try:
        wait_until(lambda: not w.auto.isChecked())
        assert not w.refresh_timer.isActive()
    finally:
        flag.unlink()
    w.close()


# ---------- 搜尋電視 ----------
def fake_mdns(ip="192.0.2.20"):
    return [("cast", ip, "MiTV-abc", 8009, {"fn": "客廳電視", "md": "MiTV-MOOQ1"}),
            ("remote", ip, "TV", 6466, {}),
            ("cast", "192.0.2.5", "Speaker-1", 8009, {"fn": "喇叭", "md": "Nest Mini"})]


def test_discover_merge():
    devices = discover.merge(fake_mdns(), [("192.0.2.20", 5555)])
    best, speaker = devices
    assert best.ip == "192.0.2.20" and best.is_tv and best.address == "192.0.2.20"
    assert (best.name, best.model, best.adb_port) == ("客廳電視", "MiTV-MOOQ1", 5555)
    assert not speaker.is_tv
    wireless = discover.merge(fake_mdns() + [("adb-wireless", "192.0.2.20", "a", 37099, {})], [])
    assert wireless[0].address == "192.0.2.20:37099"
    assert discover.merge([], []) == []


# 模擬各品牌和容易誤判的裝置（廣播內容是照 mDNS 格式編的，不是實機錄下來的）
def _cast(name, model, ca=None):
    props = {"fn": name, "md": model}
    if ca is not None:
        props["ca"] = str(ca)
    return ("cast", 8009, model, props)


def _remote(name="TV"):
    return ("remote", 6466, name, {})


VIDEO, AUDIO_ONLY = 463365, 199172
SIMULATED = [  # (說明, 是電視, 控制得了, mDNS 紀錄, 開著的埠)
    ("小米", True, True, [_cast("TV", "MiTV-MOOQ1", VIDEO), _remote()], [5555]),
    ("Sony", True, True, [_cast("客廳", "BRAVIA 4K VH2", VIDEO), _remote("BRAVIA")], []),
    ("TCL", True, True, [_cast("TCL", "Smart TV Pro", VIDEO), _remote("Smart TV Pro")], []),
    ("Sharp 只有遙控服務", True, True, [_remote("AQUOS-4K")], []),
    ("名字叫喇叭的電視", True, True, [_cast("喇叭旁邊", "X1", VIDEO), _remote("喇叭旁邊")], []),
    ("只掃到 6466", True, True, [], [6466]),
    ("只有 ADB 的盒子", True, True, [], [5555]),
    ("非 Android 的投放電視", True, False, [_cast("書房電視", "SmartCast TV", 4101)], []),
    ("沒有 ca 欄位、名稱含 TV", True, False, [_cast("Bedroom TV", "ABC-100")], []),
    ("音箱", False, False, [_cast("廚房", "Google Nest Mini", AUDIO_ONLY)], []),
    ("名稱含 TV 的音箱", False, False, [_cast("TV 旁的喇叭", "Google Nest Mini", AUDIO_ONLY)], []),
    ("Sony 音箱", False, False, [_cast("SONY SRS", "SRS-RA3000", AUDIO_ONLY)], []),
    ("TV Soundbar 沒有 ca", False, False, [_cast("Sound", "TV Soundbar S1")], []),
    ("Cast 群組", False, False, [_cast("全家", "Google Cast Group", AUDIO_ONLY)], []),
    ("手機無線偵錯", False, True, [("adb-wireless", 37099, "adb-ABC123", {})], []),
    ("名稱裡剛好有 tv 兩字母", False, False, [_cast("ActiveView", "Gadget", None)], []),
]


def _simulate(index, mdns, ports):
    ip = f"192.0.2.{100 + index}"
    return ([(kind, ip, instance, port, props) for kind, port, instance, props in mdns],
            [(ip, port) for port in ports])


def test_discover_simulated_brands():
    wrong = []
    for index, (title, is_tv, supported, mdns, ports) in enumerate(SIMULATED):
        device = discover.merge(*_simulate(index, mdns, ports))[0]
        if device.is_tv != is_tv or (is_tv and device.supported != supported):
            wrong.append((title, device.score, device.reasons))
    assert not wrong, wrong


def test_discover_ranking_prefers_controllable():
    mdns, ports = [], []
    for index, (_title, _tv, _ok, records, opened) in enumerate(SIMULATED):
        found, scanned = _simulate(index, records, opened)
        mdns += found
        ports += scanned
    ranked = [d for d in discover.merge(mdns, ports) if d.is_tv]
    flags = [d.supported for d in ranked]
    assert flags == sorted(flags, reverse=True), "控制得了的要排前面"
    assert ranked[0].can_remote and ranked[0].confidence == "很像電視"
    scores = [d.score for d in ranked if d.supported]
    assert scores == sorted(scores, reverse=True)
    assert "無法控制" in ranked[-1].label and "可能是電視" not in ranked[-1].label


def scan_with(w, devices, during=None):
    gate = threading.Event()

    def fake(log):
        gate.wait(5)
        return devices

    w.discover = fake
    w.scan_tv()
    assert not w.scan_btn.isEnabled()
    if during:
        during()
    gate.set()
    wait_until(lambda: not w.scanning)


def test_gui_scan_fills_ip():
    w = new_window()
    w.host.setText("192.0.2.99")  # 上次存的舊 IP
    scan_with(w, discover.merge(fake_mdns(), [("192.0.2.20", 5555)]))
    assert w.host.text() == "192.0.2.20", w.host.text()
    assert w.found.count() == 1 and w.scan_btn.isEnabled()  # 音箱不列入
    w.close()


def test_gui_scan_keeps_user_choice():
    two = discover.merge(fake_mdns("192.0.2.20") + fake_mdns("192.0.2.30"),
                         [("192.0.2.20", 5555), ("192.0.2.30", 5555)])
    w = new_window()
    w.host.setText("192.0.2.30")  # 上次用的電視還在
    scan_with(w, two)
    assert w.host.text() == "192.0.2.30" and w.found.count() == 2
    w.found.setCurrentIndex(0)
    w.pick_device()
    assert w.host.text() == "192.0.2.20"
    scan_with(w, two, during=lambda: w.host.setText("192.0.2.77"))  # 搜尋中手動輸入
    assert w.host.text() == "192.0.2.77"
    w.host.setText("192.0.2.30:40000")
    scan_with(w, discover.merge(fake_mdns("192.0.2.30"), []))
    assert w.host.text() == "192.0.2.30:40000" and "沒偵測到 ADB" in w.logbox.toPlainText()
    w.close()


def test_gui_scan_nothing_or_error():
    w = new_window()
    w.host.setText("192.0.2.99")
    scan_with(w, discover.merge([c for c in fake_mdns() if c[1] == "192.0.2.5"], []))
    assert w.host.text() == "192.0.2.99" and w.found.count() == 0

    def boom(log):
        raise OSError("沒有網路")

    w.discover = boom
    w.scan_tv()
    wait_until(lambda: not w.scanning)
    assert w.scan_btn.isEnabled() and "沒有網路" in w.logbox.toPlainText()
    w.close()


# ---------- 遙控協定模式（用假的電視） ----------
class FakeRemote:
    """模擬 androidtvremote2.AndroidTVRemote。"""

    def __init__(self, state, certfile, keyfile):
        self.state, self.certfile, self.keyfile = state, certfile, keyfile
        self.is_on = state.get("is_on", True)

    async def async_generate_cert_if_missing(self):
        Path(self.certfile).write_text("cert")
        Path(self.keyfile).write_text("key")

    def add_is_available_updated_callback(self, callback):
        self.state["available"] = callback

    async def async_connect(self):
        if not self.state.get("paired"):
            raise remote_tv.InvalidAuth("Need to pair")

    def keep_reconnecting(self):
        pass

    async def async_start_pairing(self):
        self.state["sent"].append("pair-start")

    async def async_finish_pairing(self, code):
        if code != "A1B2C3":
            raise remote_tv.InvalidAuth("bad code")
        self.state["paired"] = True

    def send_key_command(self, key):
        self.state["sent"].append(key)

    def send_text(self, value):
        self.state["sent"].append("text:" + value)

    def send_launch_app_command(self, app):
        self.state["sent"].append("launch:" + app)

    def disconnect(self):
        self.state["sent"].append("disconnect")


def fake_backend(state):
    state.setdefault("sent", [])
    certs = Path(tempfile.mkdtemp(dir=tmp)) / "certs"
    return lambda host: remote_tv.RemoteTV(
        host, cert_dir=certs, factory=lambda name, c, k, h: FakeRemote(state, c, k))


def test_remote_key_names_valid():
    from androidtvremote2.remotemessage_pb2 import RemoteKeyCode
    assert set(remote_tv.REMOTE_KEYS) == set(tv.KEYS)
    for name in remote_tv.REMOTE_KEYS.values():
        RemoteKeyCode.Value("KEYCODE_" + name)  # 名稱打錯會丟 ValueError


def test_remote_backend():
    state = {"paired": True}
    t = fake_backend(state)("192.0.2.1:5555")
    assert t.serial == "192.0.2.1"
    t.connect()
    key = t.cert_dir / "key.pem"
    if os.name != "nt":  # Windows 用的是另一套權限
        assert key.stat().st_mode & 0o077 == 0, "私鑰只能本人讀取"
    t.run_macro("com.example.live", "enter down", load=0, gap=0)
    assert state["sent"] == ["WAKEUP", "HOME", "launch:com.example.live",
                             "DPAD_CENTER", "DPAD_DOWN"], state["sent"]
    t.remote.is_on = False
    state["sent"].clear()
    t.key("wake")
    assert state["sent"] == ["POWER"]
    state["available"](False)  # 斷線
    expect_error(lambda: t.key("up"), "連線已中斷")
    expect_error(t.screenshot, "不能抓畫面")


def remote_window(state, code):
    w = new_window()
    w.mode.setCurrentIndex(w.mode.findData("remote"))
    w.backends["remote"] = fake_backend(state)
    w.ask_code = lambda: code
    w.host.setText("192.0.2.1")
    w.toggle_connection()
    return w


def test_gui_remote_pairing():
    state = {}
    w = remote_window(state, "A1B2C3")
    wait_until(lambda: w.tv is not None and not w.tasks)
    assert "配對成功" in w.logbox.toPlainText()
    assert w.remote.isEnabled() and w.run_btn.isEnabled() and not w.mode.isEnabled()
    # 遙控協定連上後，自動用同一個 IP 連 ADB（這裡是假的 adb）
    wait_until(lambda: w.adb is not None and w.screen.png and not w.shot_busy)
    assert w.adb.serial == "192.0.2.1:5555" and w.adb is not w.tv
    assert w.shot_btn.isEnabled() and w.auto.isEnabled() and w.apps_btn.isEnabled()
    w.load_apps()
    wait_until(lambda: w.package.count() == 2)
    state["sent"].clear()
    w.send_key("up")
    wait_until(lambda: w.pending_keys == 0)
    assert state["sent"] == ["DPAD_UP"]
    w.toggle_connection()
    wait_until(lambda: not w.tasks)
    assert w.tv is None and w.adb is None and w.mode.isEnabled()
    assert state["sent"][-1] == "disconnect" and not w.screen.png
    w.close()


def test_gui_remote_pairing_cancel_or_wrong():
    for code, message in (("", "已取消配對"), ("000000", "配對碼不正確"), ("12", "6 個字元")):
        state = {}
        w = remote_window(state, code)
        wait_until(lambda: message in w.logbox.toPlainText() and not w.tasks)
        assert w.tv is None and w.connect_btn.isEnabled() and w.mode.isEnabled(), code
        assert not state.get("paired")
        w.close()


def test_gui_remote_without_adb_then_retry():
    flag = tmp / "offline"
    flag.touch()
    try:
        w = remote_window({"paired": True}, "")
        wait_until(lambda: "按鍵遙控仍可使用" in w.logbox.toPlainText() and not w.tasks)
        assert w.tv is not None and w.adb is None and w.remote.isEnabled()
        assert w.shot_btn.isEnabled() and not (w.auto.isEnabled() or w.apps_btn.isEnabled())
    finally:
        flag.unlink()
    w.grab()  # 按「抓畫面」重試
    wait_until(lambda: w.adb is not None and w.screen.png and not w.shot_busy)
    flag.touch()  # 用到一半 ADB 斷掉：遙控保持連線，下次再重連
    try:
        w.grab()
        wait_until(lambda: w.adb is None and not w.tasks)
        assert w.tv is not None and w.remote.isEnabled()
    finally:
        flag.unlink()
    w.close()


def test_gui_adb_address_from_scan():
    w = new_window()
    w.mode.setCurrentIndex(w.mode.findData("remote"))
    w.host.setText("")
    scan_with(w, discover.merge(fake_mdns() + [("adb-wireless", "192.0.2.20", "a", 37099, {})], []))
    assert w.adb_address("192.0.2.20") == "192.0.2.20:37099"
    assert w.adb_address("192.0.2.99") == "192.0.2.99"
    w.mode.setCurrentIndex(w.mode.findData("adb"))  # 切模式時自動換成 ADB 位址
    assert w.host.text() == "192.0.2.20:37099", w.host.text()
    w.mode.setCurrentIndex(w.mode.findData("remote"))
    assert w.host.text() == "192.0.2.20"
    w.close()


def test_gui_remote_scan_uses_plain_ip():
    w = new_window()
    w.mode.setCurrentIndex(w.mode.findData("remote"))
    w.host.setText("")
    scan_with(w, discover.merge(fake_mdns() + [("adb-wireless", "192.0.2.20", "a", 37099, {})], []))
    assert w.host.text() == "192.0.2.20"
    assert "沒偵測到 ADB" not in w.logbox.toPlainText()
    w.close()


# ---------- 5 組巨集 ----------
def slot(**changes):
    return {**macros.default_slot(0), **changes}


def test_macro_store():
    path = tmp / "store" / "macros.json"
    assert len(macros.load(path)) == 5
    macros.save_slot(2, slot(name="新聞", steps="enter down*2", repeat=3), path)
    macros.save_slot(4, slot(steps="home"), path)
    loaded = macros.load(path)
    assert loaded[2]["name"] == "新聞" and loaded[2]["repeat"] == 3 and loaded[4]["steps"] == "home"
    for bad in (slot(steps="entr"), slot(repeat=0), slot(repeat=100), slot(repeat=1.5),
                slot(gap=0), slot(gap="x"), slot(app="a b"), slot(name="x" * 31),
                slot(steps="down*50", repeat=99), slot(steps=None), "abc"):
        expect_error(lambda: macros.save_slot(0, bad, path))
    for index in (-1, 5, "1", None, True):
        expect_error(lambda: macros.save_slot(index, slot(), path))
    path.write_text("壞掉的內容")
    assert macros.load(path) == [macros.default_slot(i) for i in range(5)]


def test_run_slot_repeat():
    reset()
    t = tv.TV("192.0.2.1")
    t.run_slot(slot(steps="enter down", repeat=3, gap=0))
    assert keycodes() == [23, 20] * 3, keycodes()  # 沒填 App 就不喚醒
    expect_error(lambda: t.run_slot(slot()), "還沒有內容")


def test_gui_macro_tab():
    (tmp / "macros.json").unlink(missing_ok=True)
    w = connected_window()
    assert len(w.rows) == 5
    w.toggle_record(1)
    for key in ("down", "down", "enter"):
        w.send_key(key)
        wait_until(lambda: w.pending_keys == 0)
    w.toggle_record(1)
    assert w.rows[1]["steps"].text() == "down down enter"
    assert macros.load(tmp / "macros.json")[1]["steps"] == "down down enter"
    # 手機改了第 3 組：桌面沒改過第 3 組，不能蓋掉它
    macros.save_slot(2, slot(steps="home"), tmp / "macros.json")
    w.store_macro(2)
    assert macros.load(tmp / "macros.json")[2]["steps"] == "home"
    w.reload_macros()
    assert w.rows[2]["steps"].text() == "home"
    reset()
    w.rows[1]["repeat"].setValue(2)
    w.rows[1]["gap"].setValue(0.1)
    w.run_slot(1)
    assert not w.remote.isEnabled() and w.macro_stop_btn.isEnabled()
    wait_until(lambda: w.cancel is None and not w.shot_busy)
    assert keycodes() == [20, 20, 23] * 2, keycodes()
    w.rows[0]["steps"].setText("oops")
    reset()
    w.run_slot(0)
    assert w.cancel is None and keycodes() == [] and "M1 未儲存" in w.logbox.toPlainText()
    w.close()


# ---------- 設定精靈 ----------
def wizard_window(state=None):
    w = new_window()
    w.mode.setCurrentIndex(w.mode.findData("remote"))
    w.host.setText("")
    w.settings.remove("wizard_done")
    w.settings.remove("host")
    w.discover = lambda log=None: discover.merge(fake_mdns(), [("192.0.2.20", 5555)])
    w.backends["remote"] = fake_backend(state if state is not None else {})
    return w


def idle(w):
    wait_until(lambda: not w.tasks)


def test_wizard_full_flow():
    state = {}
    w = wizard_window(state)
    assert w.should_show_wizard()
    w.open_wizard()
    z = w.wizard
    z.next()
    wait_until(lambda: z.find.host.text() == "192.0.2.20")
    z.next()
    pair = z.pair
    assert z.currentPage() is pair and not pair.isComplete() and not pair.code.isEnabled()
    pair.start()
    wait_until(lambda: pair.pairing is not None)
    pair.code.setText("a1b2")
    assert not pair.confirm.isEnabled()
    pair.code.setText("a1b2c3")  # 小寫自動轉大寫
    assert pair.code.text() == "A1B2C3" and pair.confirm.isEnabled()
    pair.submit_code()
    wait_until(lambda: pair.isComplete())
    idle(w)
    z.next()  # 開啟偵錯教學
    assert len(z.currentPage().findChildren(setup_wizard.QCheckBox)) == 7
    z.next()
    page = z.adb
    page.find_adb = lambda: str(fake)
    assert page.check_tool() and page.test.isEnabled()
    page.port_open = lambda *a: False
    page.run_test()
    wait_until(lambda: "偵錯埠沒有開" in page.status.text())
    page.port_open = lambda *a: True
    (tmp / "unauth").touch()
    page.run_test()
    wait_until(lambda: "尚未授權" in page.status.text())
    (tmp / "unauth").unlink()
    page.run_test()
    wait_until(lambda: page.verified_host == "192.0.2.20")
    idle(w)
    z.next()
    assert "✅ 已完成" in z.currentPage().summary.text()
    assert "✅ 已確認" in z.currentPage().summary.text()
    z.accept()
    wait_until(lambda: w.tv is not None and w.adb is not None and not w.shot_busy)
    assert w.wizard is None and w.host.text() == "192.0.2.20"
    assert w.mode.currentData() == "remote" and not w.should_show_wizard()
    assert not w.wizard_btn.isEnabled()
    w.close()


def test_wizard_pair_errors_and_cancel():
    state = {}
    w = wizard_window(state)
    w.open_wizard()
    z = w.wizard
    z.next()
    wait_until(lambda: z.find.isComplete() and not w.tasks)
    z.find.host.setText("不是IP")
    assert not z.find.isComplete()
    z.find.host.setText("192.0.2.20")
    z.next()
    pair = z.pair
    pair.start()
    wait_until(lambda: pair.pairing is not None)
    pair.code.setText("000000")
    pair.submit_code()
    wait_until(lambda: "配對碼不正確" in pair.status.text())
    assert not pair.isComplete() and pair.start_button.isEnabled() and pair.pairing is None
    pair.skip.setChecked(True)
    assert pair.isComplete()
    pair.start()
    wait_until(lambda: pair.pairing is not None)
    state["sent"].clear()
    z.reject()  # 等配對碼時關掉精靈，要中斷連線且不能自動連線
    idle(w)
    assert "disconnect" in state["sent"] and w.tv is None and w.wizard is None
    assert w.host.text() == "" and not w.should_show_wizard()
    w.close()


def test_wizard_closed_while_working():
    w = wizard_window()
    gate = threading.Event()

    def slow_discover(log=None):
        gate.wait(5)
        return []

    w.discover = slow_discover
    w.open_wizard()
    w.wizard.next()
    w.wizard.reject()
    gate.set()
    idle(w)  # 精靈關掉後才回來的結果不能讓程式出錯
    assert w.wizard is None
    w.close()


def test_adb_lookup_and_choose():
    saved = os.environ.pop("ADB")
    try:
        expect_error(lambda: tv.save_adb_path(str(tmp / "frame.png")), "無法執行")
        fake_version = tmp / "notadb"
        if os.name != "nt":
            fake_version.write_text("#!/bin/sh\necho hello\n")
            fake_version.chmod(0o755)
            expect_error(lambda: tv.save_adb_path(str(fake_version)), "不是 adb")
        tv.ADB_PATH_FILE.write_text(str(fake), "utf-8")
        assert tv.find_adb() == str(fake)
    finally:
        os.environ["ADB"] = saved
        tv.ADB_PATH_FILE.unlink(missing_ok=True)


# ---------- App 名稱與圖示 ----------
PNG = tv.PNG_MAGIC + b"fake"


def test_icon_choose_file():
    files = ["res/mipmap-anydpi-v26/a.xml", "res/mipmap-mdpi-v4/a.png",
             "res/mipmap-xxxhdpi-v4/a.webp", "res/mipmap-xhdpi-v4/a.png"]
    assert app_icons.best_image(files) == "res/mipmap-xxxhdpi-v4/a.webp"
    assert app_icons.best_image(["res/mipmap-television-xhdpi-v8/a.png",
                                 "res/drawable/a.png"]).startswith("res/mipmap-television")
    assert app_icons.best_image(["res/a.xml", "-x.png", "res/*.png", "res/[a].png"]) is None
    assert app_icons.is_image(PNG) and not app_icons.is_image(b"<xml>")


def test_icon_loader_split_and_cache():
    base, lang, dpi = ("/data/app/x/base.apk", "/data/app/x/split_config.zh.apk",
                       "/data/app/x/split_config.xhdpi.apk")
    read = []

    class Device:
        apk = base

        def shell(self, *args):
            return f"package:{lang}\npackage:{dpi}\npackage:{self.apk}\n"

        def exec_out(self, _unzip, _p, apk, name, timeout=0):
            read.append((apk, name))
            return PNG if name.endswith(".png") else apk.encode()

    originals = app_icons.parse_info, app_icons.resolve_files
    app_icons.parse_info = lambda manifest, table: ("名稱", {"icon": 1, "banner": 2})
    # 圖示只在解析度分割檔裡
    app_icons.resolve_files = lambda table, rid: (
        ["res/drawable-xhdpi/i.png"] if table.endswith(b"xhdpi.apk") and rid == 1 else [])
    try:
        device = Device()
        loader = app_icons.IconLoader(device, tmp / "icon_cache")
        assert loader.load("com.example.live") == ("名稱", PNG)
        assert (dpi, "res/drawable-xhdpi/i.png") in read
        assert not any(apk == lang for apk, _name in read)
        read.clear()
        assert loader.load("com.example.live") == ("名稱", PNG) and read == []  # 用快取
        device.apk = "/data/app/y/base.apk"  # App 更新
        loader.load("com.example.live")
        assert read
        expect_error(lambda: loader.load("../../etc"), "格式")
    finally:
        app_icons.parse_info, app_icons.resolve_files = originals


def test_gui_app_icons():
    w = connected_window()
    w.load_apps()
    wait_until(lambda: "圖示讀取完成：1/2" in w.logbox.toPlainText())
    index = w.package.findText("com.example.live")
    assert not w.package.itemIcon(index).isNull()
    assert w.package.itemData(index, Qt.UserRole) == "直播 App"
    w.package.setCurrentIndex(index)
    assert w.package.currentText() == "com.example.live"  # 送給電視的仍是套件名稱
    assert not w.app_icon.pixmap().isNull() and w.app_icon.toolTip() == "直播 App"
    w.package.setEditText("com.not.listed")
    assert w.app_icon.pixmap().isNull()
    w.close()


# ---------- 手機網頁：中繼伺服器 + 代理程式 ----------
class FakeTV(tv.MacroRunner):
    available = True

    def __init__(self):
        self.sent = []

    def key(self, name):
        self.sent.append(name)

    def text(self, value):
        self.sent.append("text:" + value)

    def launch(self, package, restart=False):
        self.sent.append("launch:" + package)


async def receive_until(ws, match, timeout=5):
    async with asyncio.timeout(timeout):
        while True:
            message = await ws.receive_json()
            if match(message):
                return message


async def relay_scenario():
    app_password, token = "phone-password-123", "agent-token-456789"
    runner = web.AppRunner(server.create_app(app_password, token))
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    base = f"127.0.0.1:{site._server.sockets[0].getsockname()[1]}"
    server.AUTH_FAIL_DELAY = 0
    fake = FakeTV()
    shots = screen.AdbScreen("192.0.2.1")  # 用假的 adb 抓圖
    worker = agent.Agent(fake, macro_path=tmp / "relay_macros.json", load_wait=0,
                         screen=shots)
    task = None
    try:
        async with aiohttp.ClientSession() as session:
            for path in ["/", "/app.js", "/style.css", "/manifest.webmanifest", "/healthz"]:
                async with session.get(f"http://{base}{path}") as response:
                    assert response.status == 200, path
                    assert "default-src 'self'" in response.headers["Content-Security-Policy"]
            async with session.get(f"http://{base}/server.py") as response:
                assert response.status == 404

            for hello in ({"type": "auth", "role": "phone", "token": "wrong"},
                          {"type": "auth", "role": "phone", "token": token},
                          {"type": "auth", "role": "agent", "token": app_password},
                          {"type": "auth", "role": "x", "token": app_password},
                          {"type": "cmd", "action": "key", "key": "home"}):
                async with session.ws_connect(f"http://{base}/ws") as ws:
                    await ws.send_json(hello)
                    assert (await ws.receive_json(timeout=5))["type"] == "auth_failed", hello

            async with session.ws_connect(f"http://{base}/ws") as phone:
                await phone.send_json({"type": "auth", "role": "phone", "token": app_password})
                counter = iter(range(1, 100))

                async def command(action, **extra):
                    number = next(counter)
                    await phone.send_json({"type": "cmd", "id": number, "action": action, **extra})
                    return await receive_until(
                        phone, lambda m: m["type"] == "reply" and m["id"] == number)

                reply = await command("key", key="home")  # 代理程式還沒上線
                assert not reply["ok"] and "沒有連線" in reply["error"]
                task = asyncio.create_task(worker.serve(f"ws://{base}/ws", token))
                state = await receive_until(phone, lambda m: m["type"] == "state")
                assert state["tv"] and len(state["macros"]) == 5 and fake.sent == []

                assert (await command("key", key="home"))["ok"]
                assert (await command("text", value="hi"))["ok"]
                assert fake.sent == ["home", "text:hi"]
                for extra in ({"key": "rm -rf"}, {"key": ["up"]}, {}):
                    assert not (await command("key", **extra))["ok"]
                assert not (await command("launch", app="x"))["ok"]
                assert not (await command("run", slot=0))["ok"]  # 空巨集
                assert not (await command("run", slot=9))["ok"]
                assert not (await command("save", slot=0, macro=slot(steps="bad")))["ok"]

                reply = await command("apps")
                assert reply["data"]["apps"] == ["com.example.live", "com.example.other"], reply
                reset()  # 有 ADB 時，open: 用 ADB 開啟而不是遙控協定
                fake.sent.clear()
                assert (await command("save", slot=2, macro=slot(
                    steps="open:com.example.live", gap=0.1)))["ok"]
                assert (await command("run", slot=2))["ok"]
                await receive_until(phone, lambda m: m["type"] == "state" and m["running"] is None)
                assert fake.sent == ["wake"], fake.sent
                assert any("monkey -p com.example.live" in c for c in calls())

                reset()  # 三個要求同時進來：全部成功，但只向電視抓一次
                for number in (901, 902, 903):
                    await phone.send_json({"type": "cmd", "id": number, "action": "shot"})
                got = {}
                while len(got) < 3:
                    m = await receive_until(
                        phone, lambda m: m["type"] == "reply" and m["id"] > 900)
                    got[m["id"]] = m
                assert all(m["ok"] for m in got.values()), got
                assert sum("screencap" in c for c in calls()) == 1, calls()

                reply = await command("shot")
                assert reply["ok"], reply
                picture = base64.b64decode(reply["data"]["image"])
                assert Image.open(io.BytesIO(picture)).size == (960, 540)
                (tmp / "offline").touch()
                reply = await command("shot")
                (tmp / "offline").unlink()
                assert not reply["ok"] and shots.tv is None  # 下次會重新連線
                assert (await command("shot"))["ok"]

                fake.sent.clear()
                macro = slot(name="直播", steps="enter down", repeat=2, gap=0.1,
                             app="com.example.live")
                assert (await command("save", slot=0, macro=macro))["ok"]
                reset()
                assert (await command("run", slot=0))["ok"]
                await receive_until(phone, lambda m: m["type"] == "state" and m["running"] is None)
                assert fake.sent == ["wake", "enter", "down", "enter", "down"], fake.sent
                # App 欄：有 ADB 時用 ADB 先強制關閉再開啟
                assert "force-stop com.example.live" in " ".join(calls())
                assert any("monkey -p com.example.live" in c for c in calls())
                (tmp / "offline").touch()  # ADB 連不上時退回遙控協定
                shots.tv = None
                fake.sent.clear()
                assert (await command("run", slot=0))["ok"]
                await receive_until(phone, lambda m: m["type"] == "state" and m["running"] is None)
                (tmp / "offline").unlink()
                assert fake.sent[:2] == ["wake", "launch:com.example.live"], fake.sent

                assert (await command("save", slot=1, macro=slot(steps="wait:30 enter")))["ok"]
                fake.sent.clear()
                assert (await command("run", slot=1))["ok"]
                assert not (await command("key", key="up"))["ok"]  # 執行中鎖住
                assert (await command("stop"))["ok"]
                await receive_until(phone, lambda m: m["type"] == "state" and m["running"] is None)
                assert fake.sent == []

                # 代理程式斷線時，巨集要停止
                assert (await command("run", slot=1))["ok"]
                running = worker.cancel
                task.cancel()
                await receive_until(phone, lambda m: m == {"type": "agent", "online": False})
                assert running.is_set()
    finally:
        if task:
            task.cancel()
        worker.stop()
        await runner.cleanup()


def test_screenshot_compression():
    noise = Image.effect_noise((3840, 2160), 100).convert("RGB")  # 最難壓縮的畫面
    png = io.BytesIO()
    noise.save(png, "PNG")
    data = screen.to_jpeg(png.getvalue())
    assert len(data) <= screen.MAX_BYTES and len(data) * 4 / 3 < server.MAX_MESSAGE
    assert max(Image.open(io.BytesIO(data)).size) == 960
    expect_error(lambda: screen.to_jpeg(b"not an image"), "無法解析")


def test_phone_relay_end_to_end():
    asyncio.run(relay_scenario())


def test_server_requires_strong_secrets():
    for pair in (("", ""), ("short", "x" * 20), ("same-secret-123", "same-secret-123")):
        try:
            server.create_app(*pair)
        except ValueError:
            continue
        raise AssertionError(f"應該拒絕 {pair}")
    assert agent.websocket_url("https://a.onrender.com/") == "wss://a.onrender.com/ws"
    assert agent.websocket_url("a.onrender.com") == "wss://a.onrender.com/ws"
    for bad in ("http://a.onrender.com", "ftp://x", "https://"):
        try:
            agent.websocket_url(bad)
        except ValueError:
            continue
        raise AssertionError(f"應該拒絕 {bad}")


async def lockout_scenario():
    pin, token = "135790", "agent-token-456789"
    runner = web.AppRunner(server.create_app(pin, token, agent.LOCAL_MIN_PASSWORD))
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    url = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}/ws"
    server.AUTH_FAIL_DELAY = 0
    try:
        async with aiohttp.ClientSession() as session:
            async def login(role, value):
                async with session.ws_connect(url) as ws:
                    await ws.send_json({"type": "auth", "role": role, "token": value})
                    return await ws.receive_json(timeout=5)

            assert (await login("phone", pin))["type"] == "auth_ok"
            # 同時猜 15 次，只有前 5 次會真的比對密碼
            replies = await asyncio.gather(*(login("phone", f"{n:06}") for n in range(15)))
            assert sum(not r["locked"] for r in replies) == server.LOCK_PER_IP
            assert await login("phone", pin) == {"type": "auth_failed", "locked": True}
            assert (await login("agent", token))["type"] == "auth_ok"  # 代理程式不受影響
            hub = runner.app[server.HUB]
            hub.failures = [(t - server.LOCK_WINDOW - 1, ip) for t, ip in hub.failures]
            assert (await login("phone", pin))["type"] == "auth_ok"  # 時間到自動解除
    finally:
        await runner.cleanup()


def test_short_password_lockout():
    asyncio.run(lockout_scenario())


def test_fixed_password_source():
    path = tmp / "phone_password"
    saved = os.environ.pop("APP_PASSWORD", None)
    try:
        assert agent.local_password(path)[1] is False
        path.write_text("135790\n")
        assert agent.local_password(path) == ("135790", True)
        try:  # 公開伺服器不接受短密碼
            server.create_app("135790", "agent-token-456789")
        except ValueError:
            pass
        else:
            raise AssertionError("公開模式應該拒絕短密碼")
    finally:
        if saved is not None:
            os.environ["APP_PASSWORD"] = saved


def main():
    tests = [(n, f) for n, f in globals().items() if n.startswith("test_")]
    failed = 0
    for name, fn in tests:
        try:
            fn()
            print(f"PASS  {name}")
        except Exception:
            failed += 1
            print(f"FAIL  {name}\n{traceback.format_exc()}")
    print(f"\n{len(tests) - failed}/{len(tests)} 通過")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
