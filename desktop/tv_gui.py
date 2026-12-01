#!/usr/bin/env python3
"""小米電視（Android TV）遠端控制介面 — PySide6。"""
from __future__ import annotations

import json
import sys
import threading
from datetime import datetime
from pathlib import Path

from PySide6.QtCore import QBuffer, QByteArray, QEvent, QObject, QRunnable, QSettings, QSize, Qt, QThreadPool, QTimer, Signal, Slot
from PySide6.QtGui import QIcon, QImage, QKeySequence, QPixmap, QShortcut
from PySide6.QtWidgets import (
    QApplication, QCheckBox, QComboBox, QDoubleSpinBox, QFileDialog, QFormLayout,
    QGridLayout, QGroupBox, QHBoxLayout, QInputDialog, QLabel, QLineEdit, QListView, QMainWindow,
    QMessageBox, QPlainTextEdit, QPushButton, QSizePolicy, QSpinBox, QStyledItemDelegate, QTabWidget, QVBoxLayout, QWidget,
)

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "common"))  # 共用程式

import app_icons
import audio
import macros
from audio_player import AudioPlayer
from discover import discover
from remote_tv import NeedPairing, RemoteTV
from setup_wizard import SetupWizard
from tv import OPEN_TARGET, TV, Cancelled, TVError
from video import VideoStream


class Signals(QObject):
    done = Signal(object)
    failed = Signal(object)


class Task(QRunnable):
    """在背景執行緒跑 adb，結果用 signal 送回主執行緒。"""

    def __init__(self, fn):
        super().__init__()
        self.fn = fn
        self.signals = Signals()

    def run(self):
        try:
            result = self.fn()
        except Exception as e:  # 任何錯誤都要回到介面顯示
            self.signals.failed.emit(e)
        else:
            self.signals.done.emit(result)


class AppDelegate(QStyledItemDelegate):
    """下拉清單顯示「App 名稱 + 套件名稱」；欄位裡的值仍然只有套件名稱。"""

    def initStyleOption(self, option, index):
        super().initStyleOption(option, index)
        label = index.data(Qt.UserRole)
        if label:
            option.text = f"{label}　（{index.data(Qt.DisplayRole)}）"


class ScreenView(QLabel):
    def __init__(self):
        super().__init__()
        self.placeholder = "尚無畫面\n連線後按「抓畫面」"
        self.setText(self.placeholder)
        self.original = QPixmap()
        self.png = b""
        self.setAlignment(Qt.AlignCenter)
        self.setMinimumSize(480, 270)
        self.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Ignored)
        self.setStyleSheet("background:#111; color:#888; border-radius:6px;")

    def show_png(self, data: bytes) -> bool:
        pix = QPixmap()
        if not pix.loadFromData(data, "PNG"):
            return False
        self.original, self.png = pix, data
        self._rescale()
        return True

    def show_frame(self, width: int, height: int, rgb: bytes):
        """即時影像的一格；沒有現成的 PNG，要儲存時才轉。"""
        image = QImage(rgb, width, height, width * 3, QImage.Format_RGB888)
        self.original, self.png = QPixmap.fromImage(image), b""  # fromImage 會複製資料
        self._rescale()

    @property
    def has_image(self) -> bool:
        return not self.original.isNull()

    def png_bytes(self) -> bytes:
        if self.png or not self.has_image:
            return self.png
        data = QByteArray()
        buffer = QBuffer(data)
        buffer.open(QBuffer.WriteOnly)
        self.original.save(buffer, "PNG")
        return bytes(data)

    def clear_image(self):
        self.original, self.png = QPixmap(), b""
        self.setText(self.placeholder)

    def _rescale(self):
        if not self.original.isNull():
            ratio = self.devicePixelRatioF()
            scaled = self.original.scaled(self.size() * ratio, Qt.KeepAspectRatio,
                                          Qt.SmoothTransformation)
            scaled.setDevicePixelRatio(ratio)
            self.setPixmap(scaled)

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._rescale()


class MainWindow(QMainWindow):
    macro_log = Signal(str)

    def __init__(self, settings: QSettings | None = None, macro_path=macros.DEFAULT_PATH,
                 icon_cache=app_icons.CACHE_DIR):
        super().__init__()
        self.macro_path = macro_path
        self.icon_cache = icon_cache
        self.icon_loader = app_icons.IconLoader  # 測試時可替換
        self.icon_round = 0  # 重新讀清單時，丟掉上一輪還沒做完的圖示
        self.rows: list[dict] = []
        self.recording: int | None = None
        self.setWindowTitle("小米電視遠端控制")
        self.resize(1100, 720)
        self.settings = settings or QSettings("mytvControl", "tv_gui")
        self.tv: TV | None = None
        self.adb: TV | None = None  # 抓畫面和讀 App 清單用；遙控協定模式會另外自動連
        self.adb_busy = False
        self.cancel: threading.Event | None = None  # 非 None 代表巨集執行中
        self.shot_busy = False
        self.video = None  # 播放中的即時影像
        self.video_relay: _VideoRelay | None = None
        self.video_failed = False  # 即時影像失敗後，這次連線改用定時截圖
        self.video_factory = VideoStream  # 測試時可替換
        self.sound = None  # 接收中的電視聲音
        self.sound_relay: _AudioRelay | None = None
        self.player = None
        self.sound_factory = audio.AudioStream  # 以下三個測試時可替換
        self.player_factory = AudioPlayer
        self.ask_install = self._ask_install
        self.pending_keys = 0
        self.tasks: set[Task] = set()
        self.discover = discover  # 測試時可換成假的搜尋函式
        self.backends = {"remote": RemoteTV, "adb": TV}
        self.ask_code = self._ask_code
        self.scanning = False

        # 指令池只用 1 條執行緒，確保按鍵順序；截圖另開，避免卡住按鍵
        self.cmd_pool = QThreadPool(self)
        self.cmd_pool.setMaxThreadCount(1)
        self.shot_pool = QThreadPool(self)
        self.shot_pool.setMaxThreadCount(1)
        self.wizard: SetupWizard | None = None
        self.wizard_pool = QThreadPool(self)  # 屬於主視窗，精靈關掉後背景工作仍能收尾
        self.wizard_pool.setMaxThreadCount(2)
        self.scan_pool = QThreadPool(self)
        self.scan_pool.setMaxThreadCount(1)
        self.icon_pool = QThreadPool(self)  # 讀圖示較慢，另開避免卡住按鍵和截圖
        self.icon_pool.setMaxThreadCount(2)
        self.sound_pool = QThreadPool(self)  # 安裝電視端小程式要一陣子
        self.sound_pool.setMaxThreadCount(1)

        self.refresh_timer = QTimer(self)
        self.refresh_timer.timeout.connect(self.grab)
        self.soon_timer = QTimer(self)  # 按鍵後提早抓下一張
        self.soon_timer.setSingleShot(True)
        self.soon_timer.timeout.connect(self.refresh_soon)

        self._build_ui()
        self._bind_keys()
        self.macro_log.connect(self.log)
        self._load_settings()
        self._update_enabled()

    # ---------- 介面 ----------
    def _button(self, text, slot, tip=""):
        b = QPushButton(text)
        b.setFocusPolicy(Qt.NoFocus)  # 讓方向鍵快捷鍵不被按鈕吃掉
        b.setMinimumHeight(34)
        b.setToolTip(tip)
        b.clicked.connect(lambda _checked=False: slot())
        return b

    def _key_button(self, text, key, tip=""):
        return self._button(text, lambda: self.send_key(key), tip)

    def _build_ui(self):
        root = QWidget()
        self.setCentralWidget(root)
        layout = QHBoxLayout(root)
        left, right = QVBoxLayout(), QVBoxLayout()
        layout.addLayout(left, 0)
        layout.addLayout(right, 1)

        conn = QGroupBox("連線")
        conn_box = QVBoxLayout(conn)
        row = QHBoxLayout()
        scan_row = QHBoxLayout()
        self.mode = QComboBox()
        self.mode.addItem("遙控協定（有開 ADB 會顯示畫面）", "remote")
        self.mode.addItem("ADB（可抓畫面，需開偵錯）", "adb")
        self.mode.currentIndexChanged.connect(lambda _i: self._mode_changed())
        self.wizard_btn = self._button("🧭 設定精靈（配對、開啟偵錯）", self.open_wizard)
        conn_box.addWidget(self.wizard_btn)
        conn_box.addWidget(self.mode)
        conn_box.addLayout(row)
        conn_box.addLayout(scan_row)
        self.found = QComboBox()
        self.found.setPlaceholderText("（尚未搜尋）")
        self.found.setSizeAdjustPolicy(QComboBox.AdjustToMinimumContentsLengthWithIcon)
        self.found.setMinimumContentsLength(14)
        self.found.activated.connect(lambda _i: self.pick_device())
        self.scan_btn = self._button("🔍 搜尋", self.scan_tv)
        scan_row.addWidget(self.found, 1)
        scan_row.addWidget(self.scan_btn)
        self.host = QLineEdit()
        self.host.setPlaceholderText("電視 IP，例如 192.168.31.50")
        self.host.returnPressed.connect(self.toggle_connection)
        self.connect_btn = self._button("連線", self.toggle_connection)
        row.addWidget(self.host)
        row.addWidget(self.connect_btn)
        left.addWidget(conn)

        self.remote = QGroupBox("遙控器")
        remote = QVBoxLayout(self.remote)
        power = QHBoxLayout()
        power.addWidget(self._key_button("⏻ 電源", "power"))
        power.addWidget(self._key_button("☀ 喚醒", "wake"))
        remote.addLayout(power)

        pad = QGridLayout()
        for text, key, r, c in (("▲", "up", 0, 1), ("◀", "left", 1, 0), ("OK", "enter", 1, 1),
                                ("▶", "right", 1, 2), ("▼", "down", 2, 1),
                                ("↩ 返回", "back", 3, 0), ("⌂ 首頁", "home", 3, 1),
                                ("☰ 選單", "menu", 3, 2),
                                ("音量 −", "voldown", 4, 0), ("靜音", "mute", 4, 1),
                                ("音量 +", "volup", 4, 2),
                                ("⏪", "rewind", 5, 0), ("⏯", "play", 5, 1),
                                ("⏩", "forward", 5, 2),
                                ("頻道 −", "chdown", 6, 0), ("頻道 +", "chup", 6, 2)):
            b = self._key_button(text, key)
            if r < 3:
                b.setMinimumHeight(54)
            pad.addWidget(b, r, c)
        remote.addLayout(pad)

        text_row = QHBoxLayout()
        self.text_input = QLineEdit()
        self.text_input.setPlaceholderText("輸入文字")
        self.text_input.returnPressed.connect(self.send_text)
        text_row.addWidget(self.text_input)
        text_row.addWidget(self._button("送出", self.send_text))
        remote.addLayout(text_row)
        hint = QLabel("鍵盤：方向鍵、Enter、Esc=返回、H=首頁、空白=播放\n（先點一下畫面區，游標不在輸入框時有效）")
        hint.setStyleSheet("color:gray; font-size:11px;")
        remote.addWidget(hint)
        left.addWidget(self.remote)
        left.addStretch()

        self.screen = ScreenView()
        self.screen.setFocusPolicy(Qt.ClickFocus)
        right.addWidget(self.screen, 1)

        shot_row = QHBoxLayout()
        self.shot_btn = self._button("📷 抓畫面", self.grab)
        self.auto = QCheckBox("自動更新")
        self.auto.setFocusPolicy(Qt.NoFocus)
        self.auto.toggled.connect(self._toggle_auto)
        # clicked 只有使用者親手點才會發出，程式自動關閉時不會改掉偏好
        self.auto.clicked.connect(self._auto_clicked)
        self.realtime = QCheckBox("即時影像")
        self.realtime.setFocusPolicy(Qt.NoFocus)
        self.realtime.setToolTip("連續播放電視畫面。關掉就改成每隔幾秒抓一張")
        self.realtime.toggled.connect(lambda _on: self._sync_screen())
        self.realtime.clicked.connect(self._realtime_clicked)
        # 不記住勾選狀態：打開聲音可能需要在電視上按同意，要由使用者主動開啟
        self.sound_box = QCheckBox("即時聲音")
        self.sound_box.setFocusPolicy(Qt.NoFocus)
        self.sound_box.setToolTip("在電腦播放電視聲音。第一次要在電視安裝小程式並按「允許」")
        self.sound_box.toggled.connect(self._toggle_sound)
        self.interval = QDoubleSpinBox()
        self.interval.setRange(0.5, 60)
        self.interval.setValue(2)
        self.interval.setSuffix(" 秒")
        self.interval.valueChanged.connect(lambda _v: self._toggle_auto(self.auto.isChecked()))
        self.save_btn = self._button("儲存圖片…", self.save_image)
        for w in (self.shot_btn, self.auto, self.realtime, self.sound_box, self.interval):
            shot_row.addWidget(w)
        shot_row.addStretch()
        shot_row.addWidget(self.save_btn)
        right.addLayout(shot_row)

        tabs = QTabWidget()
        macro = QWidget()
        form = QFormLayout(macro)
        # macOS 預設不拉寬欄位，長的套件名稱會被切掉
        form.setFieldGrowthPolicy(QFormLayout.AllNonFixedFieldsGrow)
        preset_row = QHBoxLayout()
        self.presets = QComboBox()
        self.presets.activated.connect(lambda _i: self.apply_preset())
        preset_row.addWidget(self.presets, 1)
        preset_row.addWidget(self._button("儲存為…", self.save_preset))
        preset_row.addWidget(self._button("刪除", self.delete_preset))
        form.addRow("常用設定", preset_row)

        app_row = QHBoxLayout()
        self.package = QComboBox()
        self.package.setEditable(True)
        self.package.lineEdit().setPlaceholderText("App 套件名稱（留空＝只送按鍵）")
        self.package.setView(QListView())  # macOS 原生選單不會套用自訂的顯示方式
        self.package.setItemDelegate(AppDelegate(self.package))
        self.package.setIconSize(QSize(32, 32))
        self.package.setMaxVisibleItems(12)
        self.app_icon = QLabel()  # 目前選到的 App 圖示
        self.app_icon.setFixedSize(32, 32)
        self.package.editTextChanged.connect(lambda _t: self._show_app_icon())
        app_row.addWidget(self.app_icon)
        app_row.addWidget(self.package, 1)
        self.package.editTextChanged.connect(self.package.setToolTip)  # 滑鼠停留看全名
        self.apps_btn = self._button("讀取 App 清單", self.load_apps)
        self.open_btn = self._button("只開啟", self.open_app)
        app_row.addWidget(self.apps_btn)
        app_row.addWidget(self.open_btn)
        form.addRow("App", app_row)

        self.steps = QLineEdit()
        self.steps.setPlaceholderText("例：enter down enter　（可用 wait:5、down*3）")
        form.addRow("按鍵腳本", self.steps)

        timing = QHBoxLayout()
        self.load_wait = QDoubleSpinBox()
        self.load_wait.setRange(0, 120)
        self.load_wait.setValue(10)
        self.load_wait.setSuffix(" 秒")
        self.gap = QDoubleSpinBox()
        self.gap.setRange(0.1, 30)
        self.gap.setSingleStep(0.5)
        self.gap.setValue(1)
        self.gap.setSuffix(" 秒")
        self.run_btn = self._button("▶ 執行", self.run_macro)
        self.stop_btn = self._button("■ 停止", self.stop_macro)
        for w in (QLabel("載入等待"), self.load_wait, QLabel("按鍵間隔"), self.gap):
            timing.addWidget(w)
        timing.addStretch()
        timing.addWidget(self.run_btn)
        timing.addWidget(self.stop_btn)
        form.addRow("時間", timing)
        tabs.addTab(macro, "一鍵看直播")
        tabs.addTab(self._build_macro_tab(), "巨集 M1–M5")
        self.insert_app.setModel(self.package.model())
        self.insert_app.setView(QListView())
        self.insert_app.setItemDelegate(AppDelegate(self.insert_app))
        self.insert_app.setIconSize(QSize(32, 32))
        self.insert_app.setInsertPolicy(QComboBox.NoInsert)
        self.insert_app.setEditText("")
        tabs.currentChanged.connect(lambda _i: self.reload_macros())
        right.addWidget(tabs)

        self.logbox = QPlainTextEdit()
        self.logbox.setReadOnly(True)
        self.logbox.setMaximumBlockCount(500)
        self.logbox.setFixedHeight(120)
        right.addWidget(self.logbox)

    def _build_macro_tab(self):
        page = QWidget()
        grid = QGridLayout(page)
        for column, title in enumerate(("名稱", "按鍵順序（例：open:套件名稱 wait:8 down*2）",
                                        "App（選填）", "次數", "間隔秒")):
            grid.addWidget(QLabel(title), 0, column)
        for i in range(macros.SLOTS):
            row = {"name": QLineEdit(), "steps": QLineEdit(), "app": QLineEdit(),
                   "repeat": QSpinBox(), "gap": QDoubleSpinBox()}
            row["name"].setFixedWidth(96)
            row["app"].setMinimumWidth(270)
            for field in ("steps", "app"):
                row[field].textChanged.connect(row[field].setToolTip)
            row["repeat"].setRange(1, 99)
            row["gap"].setRange(0.1, 30)
            row["gap"].setSingleStep(0.5)
            row["gap"].setDecimals(1)
            for column, field in enumerate(("name", "steps", "app", "repeat", "gap")):
                grid.addWidget(row[field], i + 1, column)
                row[field].editingFinished.connect(lambda i=i: self.store_macro(i))
            row["record"] = self._button("⏺ 錄製", lambda i=i: self.toggle_record(i),
                                         "按下後，用遙控器按的鍵會加到這組")
            row["run"] = self._button(f"▶ M{i + 1}", lambda i=i: self.run_slot(i),
                                      f"快捷鍵 Ctrl/⌘+{i + 1}")
            grid.addWidget(row["record"], i + 1, 5)
            grid.addWidget(row["run"], i + 1, 6)
            QShortcut(QKeySequence(f"Ctrl+{i + 1}"), self).activated.connect(
                lambda i=i: self.run_slot(i))
            self.rows.append(row)
        grid.setColumnStretch(1, 1)
        grid.setColumnStretch(2, 1)
        self.macro_stop_btn = self._button("■ 停止巨集", self.stop_macro)
        grid.addWidget(self.macro_stop_btn, macros.SLOTS + 1, 5, 1, 2)
        insert = QHBoxLayout()
        self.insert_app = QComboBox()
        self.insert_app.setEditable(True)
        self.insert_app.setMinimumWidth(240)
        self.insert_slot = QComboBox()
        self.insert_slot.addItems([f"M{i + 1}" for i in range(macros.SLOTS)])
        self.insert_apps_btn = self._button("讀取 App 清單", self.load_apps)
        insert.addWidget(QLabel("插入開啟 App："))
        insert.addWidget(self.insert_app, 1)
        insert.addWidget(self.insert_apps_btn)
        insert.addWidget(QLabel("加到"))
        insert.addWidget(self.insert_slot)
        insert.addWidget(self._button("＋ 插入", self.insert_open))
        grid.addLayout(insert, macros.SLOTS + 1, 0, 1, 5)
        return page

    # ---------- 巨集 M1–M5 ----------
    def _row_data(self, i: int) -> dict:
        row = self.rows[i]
        return {"name": row["name"].text(), "steps": row["steps"].text(),
                "app": row["app"].text(), "repeat": row["repeat"].value(),
                "gap": round(row["gap"].value(), 1)}

    def reload_macros(self):
        if self.recording is not None:
            return
        for i, (row, slot) in enumerate(zip(self.rows, macros.load(self.macro_path))):
            self.loaded_slots[i] = slot
            for field in ("name", "steps", "app"):
                row[field].setText(slot[field])
            row["repeat"].setValue(slot["repeat"])
            row["gap"].setValue(slot["gap"])

    def store_macro(self, i: int) -> dict | None:
        try:
            slot = macros.clean_slot(i, self._row_data(i))
            # 沒改過就不寫檔，免得蓋掉手機剛存的內容
            if slot != self.loaded_slots.get(i):
                macros.save_slot(i, slot, self.macro_path)
                self.loaded_slots[i] = slot
        except TVError as e:
            self.log(f"⚠ M{i + 1} 未儲存：{e}")
            return None
        return slot

    def toggle_record(self, i: int):
        previous, self.recording = self.recording, None
        if previous is not None:
            self.rows[previous]["record"].setText("⏺ 錄製")
            self.store_macro(previous)
            self.log(f"M{previous + 1} 停止錄製")
        if previous != i:
            self.recording = i
            self.rows[i]["record"].setText("⏹ 完成")
            self.log(f"M{i + 1} 錄製中：按遙控器或鍵盤，按鍵會接在原有內容後面")

    def run_slot(self, i: int):
        if not self.tv or self.cancel is not None:
            return
        if self.recording is not None:
            self.toggle_record(self.recording)
        slot = self.store_macro(i)
        if slot:
            tv, load = self.tv, self.load_wait.value()
            launcher = self._launcher(tv)
            self._start_job(lambda cancel: tv.run_slot(slot, cancel, self.macro_log.emit, load,
                                                       launcher=launcher))

    def changeEvent(self, event):
        super().changeEvent(event)
        if event.type() == QEvent.WindowStateChange and hasattr(self, "video_factory") \
                and hasattr(self, "realtime"):
            self._sync_screen()  # 縮到最小時停止，看得到時再繼續
        # 切回視窗時重讀，才看得到手機改過的巨集
        if event.type() == QEvent.ActivationChange and self.isActiveWindow() and self.rows:
            focus = QApplication.focusWidget()
            if not any(focus is w for row in self.rows for w in row.values()):
                self.reload_macros()

    def _bind_keys(self):
        # 快捷鍵只在畫面區有焦點時生效，打字時不會誤送到電視
        for seq, key in ((Qt.Key_Up, "up"), (Qt.Key_Down, "down"), (Qt.Key_Left, "left"),
                         (Qt.Key_Right, "right"), (Qt.Key_Return, "enter"),
                         (Qt.Key_Enter, "enter"), (Qt.Key_Escape, "back"),
                         (Qt.Key_Backspace, "back"), (Qt.Key_H, "home"),
                         (Qt.Key_Space, "play")):
            shortcut = QShortcut(QKeySequence(seq), self.screen)
            shortcut.setContext(Qt.WidgetShortcut)
            shortcut.activated.connect(lambda k=key: self.send_key(k))

    # ---------- 背景工作 ----------
    def submit(self, fn, on_done=None, on_fail=None, pool=None):
        task = Task(fn)
        task.setAutoDelete(False)
        self.tasks.add(task)  # 保留參考，避免 signal 送達前被回收

        def done(result):
            self.tasks.discard(task)
            if on_done:
                on_done(result)

        def failed(error):
            self.tasks.discard(task)
            self.log(f"⚠ {error}")
            if on_fail:
                on_fail(error)

        # 透過 bound method 連接，確保 callback 在主執行緒執行
        relay = _Relay(self, done, failed)
        task.signals.done.connect(relay.done)
        task.signals.failed.connect(relay.failed)
        (pool or self.cmd_pool).start(task)

    def log(self, message: str):
        self.logbox.appendPlainText(f"{datetime.now():%H:%M:%S}  {message}")

    def _update_enabled(self):
        connected, running = self.tv is not None, self.cancel is not None
        self.remote.setEnabled(connected and not running)
        self.auto.setEnabled(connected and self.adb is not None)
        self.realtime.setEnabled(connected and self.adb is not None)
        self.sound_box.setEnabled(connected and self.adb is not None)
        self._update_screen_controls()
        for w in (self.open_btn, self.run_btn):
            w.setEnabled(connected and not running)
        for w in (self.apps_btn, self.insert_apps_btn):
            w.setEnabled(connected and not running and self.adb is not None)
        self.mode.setEnabled(not connected)
        self.wizard_btn.setEnabled(not connected)
        self.stop_btn.setEnabled(running)
        self.macro_stop_btn.setEnabled(running)
        for row in self.rows:
            row["run"].setEnabled(connected and not running)
            row["record"].setEnabled(connected and not running)
        if self.recording is not None and not connected:
            self.toggle_record(self.recording)
        self.save_btn.setEnabled(self.screen.has_image)
        self.connect_btn.setText("中斷" if connected else "連線")
        self.connect_btn.setEnabled(not running)
        self.host.setEnabled(not connected)
        self.found.setEnabled(not connected)
        self.scan_btn.setEnabled(not connected and not self.scanning)

    # ---------- 動作 ----------
    def toggle_connection(self):
        if self.cancel is not None:
            return
        if self.tv:
            tv, self.tv = self.tv, None
            self.adb = None  # 不執行 adb disconnect，手機代理程式可能正在用同一條
            self.auto.setChecked(False)
            self.sound_box.setChecked(False)
            self._sync_screen()
            self.screen.clear_image()
            self._update_enabled()
            self.submit(tv.disconnect, lambda _: self.log("已中斷連線"))
            return
        try:
            tv = self.backends[self.mode.currentData()](self.host.text())
        except TVError as e:
            self.log(f"⚠ {e}")
            return
        for w in (self.connect_btn, self.host, self.found, self.scan_btn, self.mode):
            w.setEnabled(False)
        self.log(f"連線到 {tv.serial} …")
        self._connect(tv, may_pair=True)

    def _connect(self, tv, may_pair: bool):
        def done(_):
            self.tv = tv
            self.video_failed = False
            self.log("已連線")
            self._save_settings()
            self._update_enabled()
            self.screen.setFocus()
            if tv.can_screenshot:  # ADB 模式
                self.adb = tv
                self._update_enabled()
                self._start_screen()
            else:
                self.attach_adb()

        def failed(error):
            if may_pair and isinstance(error, NeedPairing):
                self._pair(tv)
            else:
                self._abandon(tv)

        self.submit(tv.connect, done, failed)

    # ---------- 自動取得 ADB ----------
    def adb_address(self, ip: str) -> str:
        """搜尋結果有偵錯埠就用它（無線偵錯的埠號不固定），否則用同一個 IP 的 5555。"""
        for index in range(self.found.count()):
            device = self.found.itemData(index)
            if device.ip == ip and device.adb_port:
                return device.address
        return ip

    def attach_adb(self):
        """遙控協定模式：用同一台電視的 IP 自動連 ADB，失敗不影響按鍵遙控。"""
        if not self.tv or self.adb is not None or self.adb_busy:
            return
        main = self.tv
        try:
            candidate = self.backends["adb"](self.adb_address(main.serial.partition(":")[0]))
        except TVError as e:
            self.log(f"⚠ 無法使用 ADB：{e}")
            return
        self.adb_busy = True
        self.log(f"自動連線 ADB {candidate.serial} …")

        def done(_):
            self.adb_busy = False
            if self.tv is not main:  # 等待期間已經中斷或換電視
                self._reattach()
                return
            self.adb = candidate
            self.log("ADB 已連上，可以抓畫面和讀取 App 清單")
            self._update_enabled()
            self._start_screen()

        def failed(_):
            self.adb_busy = False
            if self.tv is not main:
                self._reattach()
                return
            self.log("按鍵遙控仍可使用。要看畫面：電視開啟網路偵錯並允許授權，再按「抓畫面」")

        self.submit(candidate.connect, done, failed, pool=self.shot_pool)

    def _reattach(self):
        if self.tv and not self.tv.can_screenshot:
            self.attach_adb()

    def _pair(self, tv):
        self.log("開始配對，請看電視畫面上的配對碼 …")

        def ask(_):
            code = self.ask_code()
            if not code:
                self.log("已取消配對")
                self._abandon(tv)
                return
            self.submit(lambda: tv.finish_pairing(code), paired, lambda _e: self._abandon(tv))

        def paired(_):
            self.log("配對成功")
            self._connect(tv, may_pair=False)

        self.submit(tv.start_pairing, ask, lambda _e: self._abandon(tv))

    def _ask_code(self) -> str:
        code, ok = QInputDialog.getText(self, "電視配對", "輸入電視畫面上顯示的 6 碼配對碼：")
        return code.strip() if ok else ""

    def _abandon(self, tv):
        """連線失敗或取消：關掉殘留連線，讓介面回到可再次連線。"""
        if hasattr(tv, "start_pairing"):
            self.submit(tv.disconnect)
        self._update_enabled()

    def _mode_changed(self):
        remote = self.mode.currentData() == "remote"
        device = self.found.currentData()
        if device and not self.tv and self.host.text().partition(":")[0] == device.ip:
            self.host.setText(device.ip if remote else device.address)
        self.screen.placeholder = ("尚無畫面（需電視開啟網路偵錯）\n點一下這裡可用鍵盤遙控" if remote
                                   else "尚無畫面\n連線後按「抓畫面」")
        if not self.screen.has_image:
            self.screen.clear_image()
        self.package.lineEdit().setPlaceholderText(
            "App 套件名稱或網址（留空＝只送按鍵）" if remote else "App 套件名稱（留空＝只送按鍵）")

    # ---------- 設定精靈 ----------
    def should_show_wizard(self) -> bool:
        """沒跑過精靈、也沒有成功連過電視時，啟動就帶使用者設定。"""
        return not (self.settings.value("wizard_done", "") or self.settings.value("host", ""))

    def open_wizard(self):
        if self.tv or self.wizard is not None:
            return
        self.wizard = SetupWizard(self)
        # 不用 WindowModal：macOS 會變成沒有標題列和關閉鈕的附著面板
        self.wizard.setWindowModality(Qt.ApplicationModal)
        self.wizard.show()

    def wizard_finished(self, accepted: bool, host: str, mode: str, adb_address: str,
                        can_connect: bool):
        wizard, self.wizard = self.wizard, None
        if wizard is not None:
            wizard.deleteLater()
        self.settings.setValue("wizard_done", "1")  # 按「稍後再說」就不再自動跳出
        if not accepted:
            return
        self.mode.setCurrentIndex(self.mode.findData(mode))
        self.host.setText(adb_address if mode == "adb" else host)
        self._save_settings()
        self.log("設定完成")
        if can_connect and not self.tv:
            self.toggle_connection()

    # ---------- 搜尋電視 ----------
    def scan_tv(self):
        if self.tv or self.scanning:
            return
        self.scanning = True
        before = self.host.text()  # 搜尋期間使用者若改過欄位，就不覆蓋
        self.scan_btn.setEnabled(False)
        self.scan_btn.setText("搜尋中…")
        self.log("搜尋區網上的電視（約 5–15 秒）…")

        def finished():
            self.scanning = False
            self.scan_btn.setText("🔍 搜尋")
            # 連線進行中時 host 是停用的，不能把按鈕打開
            self.scan_btn.setEnabled(self.tv is None and self.host.isEnabled())

        def done(devices):
            finished()
            self._show_devices(devices, before)

        self.submit(lambda: self.discover(self.macro_log.emit), done,
                    lambda _e: finished(), pool=self.scan_pool)

    def _show_devices(self, devices, before: str):
        tvs = [d for d in devices if d.is_tv]
        self.found.clear()
        for device in tvs:
            self.found.addItem(device.label, device)
        if not tvs:
            self.found.setPlaceholderText("（沒找到電視）")
            self.log("沒找到電視：請確認電視已開機、和 Mac 連同一個 Wi-Fi，再按「搜尋」")
            return
        # 上次用的電視還在就沿用，否則選最像電視的第一台
        saved_ip = before.strip().partition(":")[0]
        index = next((i for i, d in enumerate(tvs) if d.ip == saved_ip), 0)
        self.found.setCurrentIndex(index)
        device = tvs[index]
        self.log(f"找到 {len(tvs)} 台電視" + ("，可從選單切換" if len(tvs) > 1 else ""))
        if self.tv or not self.host.isEnabled() or self.host.text() != before:
            return
        # 同一台但沒偵測到偵錯埠時，保留使用者自己填的埠號
        if self.mode.currentData() == "remote":
            self._fill(device.ip, device)
        elif not (device.ip == saved_ip and device.adb_port is None):
            self._fill(device.address, device)
        if not device.supported:
            self.log("⚠ 這台沒有 Android TV 遙控服務也沒有 ADB（例如三星、LG 的系統），本程式無法控制")
        self._warn_no_adb(device)

    def _fill(self, address: str, device):
        self.host.setText(address)
        self.log(f"已代入 {address}（{device.name or '未命名'}）")

    def pick_device(self):
        device = self.found.currentData()
        if device and not self.tv:
            self.host.setText(device.ip if self.mode.currentData() == "remote"
                              else device.address)
            self._warn_no_adb(device)

    def _warn_no_adb(self, device):
        if self.mode.currentData() == "adb" and device.adb_port is None:
            self.log("⚠ 這台沒偵測到 ADB 偵錯埠，請在電視的「開發人員選項」開啟網路偵錯後再搜尋")

    def send_key(self, key: str):
        # 限制排隊數量，長按方向鍵時電視才不會事後一直跑
        if not self.tv or self.cancel is not None or self.pending_keys >= 3:
            return
        tv = self.tv
        self.pending_keys += 1

        def finish(_):
            self.pending_keys -= 1

        def sent(result):
            finish(result)
            if self.auto.isChecked() and self.video is None:
                self.soon_timer.start(300)

        self.submit(lambda: tv.key(key), sent, finish)
        if self.recording is not None:
            steps = self.rows[self.recording]["steps"]
            steps.setText(f"{steps.text()} {key}".strip())

    def send_text(self):
        value = self.text_input.text()
        if self.tv and value and self.cancel is None:
            tv = self.tv
            self.submit(lambda: tv.text(value), lambda _: self.text_input.clear())

    def refresh_soon(self):
        if not self.auto.isChecked():
            return
        if self.shot_busy:  # 抓到一半才按的鍵，抓完要再補一張
            self.soon_timer.start(200)
        else:
            self.grab()

    def grab(self):
        if not self.tv or self.shot_busy or self.video is not None:
            return
        if self.adb is None:
            self.attach_adb()
            return
        tv, adb = self.tv, self.adb
        self.shot_busy = True

        def done(data):
            self.shot_busy = False
            if tv is not self.tv or self.video is not None:  # 即時影像已經接手
                return
            if not self.screen.show_png(data):
                self.log("⚠ 圖片無法解析")
            self.save_btn.setEnabled(self.screen.has_image)

        def failed(_):
            self.shot_busy = False
            if self.auto.isChecked():
                self.auto.setChecked(False)
                self.log("已停止自動更新")
            if self.adb is adb and adb is not self.tv:
                self.adb = None  # 下次按「抓畫面」重新連 ADB
                self.sound_box.setChecked(False)
                self._sync_screen()
                self._update_enabled()

        self.submit(adb.screenshot, done, failed, pool=self.shot_pool)

    def _start_screen(self):
        """ADB 可用時顯示畫面；使用者沒關掉的話就持續更新。"""
        if self.settings.value("auto_shot", "on") != "off":
            self.auto.setChecked(True)
        self._sync_screen()
        self.grab()  # 即時影像播放中會直接略過

    def _toggle_auto(self, on: bool):
        self._sync_screen()

    def _auto_clicked(self, on: bool):
        self.settings.setValue("auto_shot", "on" if on else "off")
        if on:
            self._retry_video()

    def _realtime_clicked(self, on: bool):
        self.settings.setValue("live_video", "on" if on else "off")
        if on:
            self._retry_video()
        else:
            self.grab()

    def _retry_video(self):
        self.video_failed = False
        self._sync_screen()

    # ---------- 即時影像 ----------
    def _sync_screen(self):
        """依目前狀態決定要播即時影像、定時截圖，或都不要。"""
        live = self.tv is not None and self.auto.isChecked()
        stream = (live and self.adb is not None and self.realtime.isChecked()
                  and not self.video_failed and not self.isMinimized())
        if stream and self.video is None:
            self._start_video()
        elif not stream:
            self._stop_video()
        if live and self.video is None and not self.isMinimized():
            self.refresh_timer.start(int(self.interval.value() * 1000))
        else:
            self.refresh_timer.stop()
        self._update_screen_controls()

    def _update_screen_controls(self):
        playing = self.video is not None
        # ADB 還沒連上時，按「抓畫面」可以重試
        self.shot_btn.setEnabled(self.tv is not None and not playing)
        self.interval.setEnabled(not playing)

    def _start_video(self):
        relay = _VideoRelay(self)
        try:
            video = self.video_factory(self.adb, relay.push_frame, relay.push_error)
            self.video, self.video_relay = video, relay
            video.start()
        except Exception as e:
            self.video_relay = relay
            self._video_error(relay, str(e))

    def _stop_video(self, wait: float = 0):
        video, self.video = self.video, None
        relay, self.video_relay = self.video_relay, None
        if video is not None:
            video.stop(wait)
        if relay is not None:
            relay.deleteLater()

    def _video_frame(self, relay):
        frame = relay.take_frame()
        if relay is self.video_relay and frame:  # 舊串流晚到的畫面不要蓋掉
            self.screen.show_frame(*frame)
            self.save_btn.setEnabled(True)

    def _video_error(self, relay, message: str):
        if relay is not self.video_relay:
            return
        self.video_failed = True
        self.log(f"⚠ 即時影像中斷：{message}（改用定時截圖，重新勾選「即時影像」可再試）")
        self._sync_screen()
        self.grab()

    # ---------- 即時聲音 ----------
    def _toggle_sound(self, on: bool):
        if not on:
            self._stop_sound()
            return
        adb = self.adb
        if self.tv is None or adb is None:
            self.sound_box.setChecked(False)
            return
        relay = self.sound_relay = _AudioRelay(self)  # 這一次嘗試的代號，取消後就作廢

        def current() -> bool:
            return relay is self.sound_relay and adb is self.adb

        def failed(_):
            if current():
                self.sound_box.setChecked(False)

        def listen(_=None):
            if not current():
                return
            try:
                self.sound = self.sound_factory(adb, relay.push_status, relay.push_start,
                                                relay.push_data, relay.push_error)
                self.sound.start()
            except Exception as e:
                self._sound_error(relay, str(e))

        def checked(present):
            if not current():
                return
            if present:
                listen()
            elif self.ask_install():
                self.log("正在電視上安裝或更新「tv 聲音傳送」…（電視若跳出安裝確認，請按允許）")
                self.submit(lambda: audio.install(adb), listen, failed, pool=self.sound_pool)
            else:
                self.log("沒有安裝，不開啟聲音")
                self.sound_box.setChecked(False)

        self.submit(lambda: audio.installed(adb), checked, failed, pool=self.sound_pool)

    def _ask_install(self) -> bool:
        answer = QMessageBox.question(
            self, "需要在電視安裝或更新小程式",
            "要在電腦聽到電視聲音，需要在電視安裝新版「tv 聲音傳送」（很小，只擷取正在播放的聲音，"
            "不使用麥克風錄音，聲音只透過 ADB 傳給這台電腦）。\n\n"
            "安裝或更新後，電視會詢問擷取同意（第一次還會問錄音權限）；正在聽的其他裝置會中斷。要繼續嗎？")
        return answer == QMessageBox.Yes

    def _stop_sound(self, wait: float = 0):
        sound, self.sound = self.sound, None
        relay, self.sound_relay = self.sound_relay, None
        player, self.player = self.player, None
        if sound is not None:
            sound.stop(wait)
        if player is not None:
            player.close()
        if relay is not None:
            relay.deleteLater()

    def _sound_started(self, relay, rate: int):
        if relay is not self.sound_relay:
            return
        try:
            self.player = self.player_factory(rate, self)
        except Exception as e:
            self._sound_error(relay, str(e))
            return
        self.log("開始播放電視聲音（和畫面分開傳送，可能不完全同步）")

    def _sound_data(self, relay):
        chunk = relay.take_data()
        if relay is self.sound_relay and self.player is not None and chunk:
            self.player.write(chunk)

    def _sound_error(self, relay, message: str):
        if relay is not self.sound_relay:
            return
        self.log(f"⚠ 即時聲音停止：{message}")
        self.sound_box.setChecked(False)

    def save_image(self):
        if not self.screen.has_image:
            return
        data = self.screen.png_bytes()  # 先取下這一格，選檔名時畫面還在動
        default = f"tv_{datetime.now():%Y%m%d_%H%M%S}.png"
        path, _ = QFileDialog.getSaveFileName(self, "儲存畫面", default, "PNG (*.png)")
        if not path:
            return
        try:
            with open(path, "wb") as f:
                f.write(data)
            self.log(f"已儲存 {path}")
        except OSError as e:
            self.log(f"⚠ 儲存失敗：{e}")

    def load_apps(self):
        if not self.tv or not self.adb:
            return

        adb = self.adb

        def done(apps):
            if adb is not self.adb:
                return
            current = self.package.currentText()
            self.package.clear()
            self.package.addItems(apps)
            self.package.setEditText(current)
            self.log(f"讀到 {len(apps)} 個第三方 App，圖示讀取中…")
            self._load_icons(adb, apps)

        self.submit(adb.packages, done)

    def _load_icons(self, adb, apps: list[str]):
        self.icon_round += 1
        current_round = self.icon_round
        loader = self.icon_loader(adb, self.icon_cache)
        result = {"left": len(apps), "icons": 0}

        def stale() -> bool:
            return current_round != self.icon_round or self.adb is not adb

        def fetch(package):
            for _attempt in range(2):  # 實測偶爾會讀失敗一次，重試就好
                if stale():
                    break
                try:
                    return loader.load(package)
                except TVError:
                    pass
            return None  # 個別 App 讀不到就維持沒有圖示

        def done(package, info):
            if stale():
                return
            index = self.package.findText(package, Qt.MatchExactly)
            if info and index >= 0:
                label, image = info
                self.package.setItemData(index, label, Qt.UserRole)
                pixmap = QPixmap()
                if image and pixmap.loadFromData(image):
                    self.package.setItemIcon(index, QIcon(pixmap))
                    result["icons"] += 1
                self._show_app_icon()
            result["left"] -= 1
            if not result["left"]:
                view = self.package.view()
                view.setMinimumWidth(view.sizeHintForColumn(0) + 24)
                self.log(f"圖示讀取完成：{result['icons']}/{len(apps)} 個有圖示")

        for package in apps:
            self.submit(lambda p=package: fetch(p), lambda info, p=package: done(p, info),
                        pool=self.icon_pool)

    def _show_app_icon(self):
        index = self.package.findText(self.package.currentText().strip(), Qt.MatchExactly)
        icon = self.package.itemIcon(index) if index >= 0 else QIcon()
        self.app_icon.setPixmap(icon.pixmap(32, 32) if not icon.isNull() else QPixmap())
        label = self.package.itemData(index, Qt.UserRole) if index >= 0 else None
        self.app_icon.setToolTip(label or "")

    def open_app(self):
        name = self.package.currentText().strip()
        if self.tv and name:
            tv = self.tv
            self.submit(lambda: tv.launch(name), lambda _: self.log(f"已送出開啟 {name} 的指令"))

    def run_macro(self):
        if not self.tv or self.cancel is not None:
            return
        tv = self.tv
        package = self.package.currentText().strip()
        steps, load, gap = self.steps.text(), self.load_wait.value(), self.gap.value()
        self._save_settings()
        launcher = self._launcher(tv)
        self._start_job(lambda cancel: tv.run_macro(package, steps, load, gap, cancel,
                                                    self.macro_log.emit, launcher=launcher))

    def _launcher(self, tv):
        """套件名稱優先用 ADB 開啟（遙控協定只能靠商店連結，不一定開得起來）。"""
        adb = self.adb

        def launch(target, restart=False):
            if adb is not None and "://" not in target:
                adb.launch(target, restart=restart)
            else:
                tv.launch(target, restart=restart)

        return launch

    def insert_open(self):
        package = self.insert_app.currentText().strip()
        index = self.insert_slot.currentIndex()
        if not OPEN_TARGET.fullmatch(package):
            self.log("⚠ 請先選 App，或輸入套件名稱（清單要先按「讀取 App 清單」）")
            return
        steps = self.rows[index]["steps"]
        steps.setText(f"{steps.text()} open:{package} wait:8".strip())
        if self.store_macro(index):
            self.log(f"已加到 M{index + 1}：open:{package}（後面附 wait:8 等 App 載入）")

    def _start_job(self, job):
        """執行腳本或巨集：期間鎖住手動按鍵，並可按停止。"""
        self.cancel = cancel = threading.Event()
        self._update_enabled()

        def finished():
            self.cancel = None
            self._update_enabled()
            self.grab()

        def done(_):
            self.log("腳本完成")
            finished()

        def failed(error):
            if not isinstance(error, Cancelled):
                self.log("腳本中止")
            finished()

        self.submit(lambda: job(cancel), done, failed)

    def stop_macro(self):
        if self.cancel:
            self.cancel.set()

    # ---------- 常用設定 ----------
    def _preset_data(self) -> dict:
        try:
            data = json.loads(self.settings.value("presets", "{}"))
        except (TypeError, ValueError):
            return {}
        return data if isinstance(data, dict) else {}

    def _refresh_presets(self, select: str = ""):
        self.presets.clear()
        self.presets.addItems(sorted(self._preset_data()))
        self.presets.setCurrentIndex(self.presets.findText(select))
        self.presets.setPlaceholderText("（選擇已儲存的設定）")

    def apply_preset(self):
        p = self._preset_data().get(self.presets.currentText())
        if p:
            self.package.setEditText(p.get("package", ""))
            self.steps.setText(p.get("steps", ""))
            self.load_wait.setValue(p.get("load", 10))
            self.gap.setValue(p.get("gap", 1))

    def save_preset(self, name: str | None = None):
        if name is None:
            name, ok = QInputDialog.getText(self, "儲存常用設定", "名稱（例如：看新聞直播）",
                                            text=self.presets.currentText())
            if not ok:
                return
        name = name.strip()
        if not name:
            return
        data = self._preset_data()
        data[name] = {"package": self.package.currentText().strip(), "steps": self.steps.text(),
                      "load": self.load_wait.value(), "gap": self.gap.value()}
        self.settings.setValue("presets", json.dumps(data, ensure_ascii=False))
        self._refresh_presets(name)
        self.log(f"已儲存設定「{name}」")

    def delete_preset(self):
        data = self._preset_data()
        name = self.presets.currentText()
        if data.pop(name, None) is not None:
            self.settings.setValue("presets", json.dumps(data, ensure_ascii=False))
            self._refresh_presets()
            self.log(f"已刪除設定「{name}」")

    def _load_settings(self):
        self.mode.setCurrentIndex(max(0, self.mode.findData(self.settings.value("mode", "remote"))))
        self._mode_changed()
        self.host.setText(self.settings.value("host", ""))
        self.realtime.setChecked(self.settings.value("live_video", "on") != "off")
        self.package.setEditText(self.settings.value("package", ""))
        self.steps.setText(self.settings.value("steps", ""))
        self._refresh_presets()
        self.loaded_slots: dict[int, dict] = {}
        self.reload_macros()

    def _save_settings(self):
        self.settings.setValue("mode", self.mode.currentData())
        self.settings.setValue("host", self.host.text().strip())
        self.settings.setValue("package", self.package.currentText().strip())
        self.settings.setValue("steps", self.steps.text())

    def closeEvent(self, event):
        self.refresh_timer.stop()
        self.soon_timer.stop()
        self._stop_video(wait=3)
        self._stop_sound(wait=3)
        self.sound_pool.clear()
        self.sound_pool.waitForDone(3000)
        self.stop_macro()
        if self.recording is not None:
            self.toggle_record(self.recording)
        self._save_settings()
        self.cmd_pool.clear()
        self.shot_pool.clear()
        if self.wizard is not None:
            self.wizard.reject()
        self.wizard_pool.clear()
        self.scan_pool.clear()
        self.icon_round += 1
        self.icon_pool.clear()
        self.cmd_pool.waitForDone(3000)
        self.shot_pool.waitForDone(3000)
        self.scan_pool.waitForDone(3000)
        self.wizard_pool.waitForDone(3000)
        self.icon_pool.waitForDone(3000)
        super().closeEvent(event)


class _VideoRelay(QObject):
    """把串流執行緒的畫面交給主執行緒；介面忙不過來時只留最新一格。"""

    ready = Signal()
    broke = Signal(str)

    def __init__(self, window: MainWindow):
        super().__init__(window)
        self.window = window
        self.lock = threading.Lock()
        self.latest = None
        self.ready.connect(self._on_ready, Qt.QueuedConnection)
        self.broke.connect(self._on_broke, Qt.QueuedConnection)

    def push_frame(self, width: int, height: int, rgb: bytes):
        with self.lock:
            waiting, self.latest = self.latest is not None, (width, height, rgb)
        if not waiting:
            self._emit(self.ready)

    def push_error(self, message: str):
        self._emit(self.broke, message)

    @staticmethod
    def _emit(signal, *args):
        try:
            signal.emit(*args)
        except RuntimeError:  # 視窗已經關掉
            pass

    def take_frame(self):
        with self.lock:
            frame, self.latest = self.latest, None
        return frame

    @Slot()
    def _on_ready(self):
        self.window._video_frame(self)

    @Slot(str)
    def _on_broke(self, message: str):
        self.window._video_error(self, message)


class _AudioRelay(QObject):
    """把聲音執行緒的資料交給主執行緒。"""

    status = Signal(str)
    started = Signal(int)
    ready = Signal()
    broke = Signal(str)

    def __init__(self, window: MainWindow):
        super().__init__(window)
        self.window = window
        self.lock = threading.Lock()
        self.pending = bytearray()
        self.status.connect(self._on_status, Qt.QueuedConnection)
        self.started.connect(self._on_started, Qt.QueuedConnection)
        self.ready.connect(self._on_ready, Qt.QueuedConnection)
        self.broke.connect(self._on_broke, Qt.QueuedConnection)

    def push_status(self, message: str):
        _VideoRelay._emit(self.status, message)

    def push_start(self, rate: int):
        _VideoRelay._emit(self.started, rate)

    def push_data(self, chunk: bytes):
        with self.lock:
            waiting = bool(self.pending)
            self.pending += chunk
            del self.pending[:-192000 or None]  # 介面卡住時最多留 1 秒
        if not waiting:
            _VideoRelay._emit(self.ready)

    def push_error(self, message: str):
        _VideoRelay._emit(self.broke, message)

    def take_data(self) -> bytes:
        with self.lock:
            chunk, self.pending = bytes(self.pending), bytearray()
        return chunk

    @Slot(str)
    def _on_status(self, message: str):
        if self is self.window.sound_relay:
            self.window.log(message)

    @Slot(int)
    def _on_started(self, rate: int):
        self.window._sound_started(self, rate)

    @Slot()
    def _on_ready(self):
        self.window._sound_data(self)

    @Slot(str)
    def _on_broke(self, message: str):
        self.window._sound_error(self, message)


class _Relay(QObject):
    """屬於主執行緒的接收端：讓背景 signal 的處理排回主執行緒。"""

    def __init__(self, parent, on_done, on_fail):
        super().__init__(parent)
        self.on_done, self.on_fail = on_done, on_fail

    @Slot(object)
    def done(self, result):
        self.deleteLater()
        self.on_done(result)

    @Slot(object)
    def failed(self, error):
        self.deleteLater()
        self.on_fail(error)


def self_check() -> int:
    """打包後的程式確認視窗和需要的元件都帶到了（CI 使用，不連電視）。"""
    import tempfile

    from PySide6.QtGui import QImageReader

    app = QApplication.instance() or QApplication(sys.argv[:1])
    folder = tempfile.mkdtemp()
    window = MainWindow(QSettings(f"{folder}/s.ini", QSettings.IniFormat),
                        macro_path=f"{folder}/m.json", icon_cache=f"{folder}/icons")
    window.open_wizard()
    app.processEvents()
    formats = {bytes(f).decode() for f in QImageReader.supportedImageFormats()}
    missing = {"png", "jpg", "webp"} - formats
    if missing:
        raise RuntimeError(f"缺少圖片格式支援：{missing}")
    import pyaxmlparser.arscparser  # noqa: F401
    import pyaxmlparser.resources.public as public

    data = Path(public.__file__).parent  # 解析 App 資訊需要隨附的資料檔
    if not any((data / n).is_file() for n in ('public.xml', 'public.json')):
        raise RuntimeError('缺少 pyaxmlparser 資料檔')
    from androidtvremote2 import AndroidTVRemote  # noqa: F401
    from zeroconf import Zeroconf  # noqa: F401

    from video import H264Decoder

    H264Decoder()  # 即時影像的解碼元件
    from PySide6.QtMultimedia import QAudioSink  # noqa: F401

    window.close()
    return 0


def main():
    if "--self-check" in sys.argv:
        try:
            code = self_check()
        except Exception:
            import traceback

            if sys.stderr:  # Windows 無主控台版本沒有 stderr
                traceback.print_exc()
            code = 1
        sys.exit(code)
    app = QApplication(sys.argv)
    window = MainWindow()
    window.show()
    if window.should_show_wizard():
        QTimer.singleShot(0, window.open_wizard)
    else:
        QTimer.singleShot(0, window.scan_tv)  # 啟動後自動搜尋並代入 IP
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
