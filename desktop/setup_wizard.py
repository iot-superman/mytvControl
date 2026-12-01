"""首次使用的設定精靈：找電視 → 配對 → 開啟網路偵錯 → 確認畫面功能 → 電視聲音。"""
from __future__ import annotations

import sys
import threading

from PySide6.QtCore import Qt, QThreadPool, QUrl, Signal
from PySide6.QtGui import QDesktopServices, QKeySequence, QShortcut
from PySide6.QtWidgets import (
    QCheckBox, QComboBox, QFileDialog, QFrame, QHBoxLayout, QLabel, QLineEdit,
    QPushButton, QScrollArea, QTabWidget, QVBoxLayout, QWidget, QWizard, QWizardPage,
)

import audio
from discover import ADB_PORT, port_open
from remote_tv import NeedPairing
from tv import TVError, find_adb, parse_host, save_adb_path

ADB_DOWNLOAD = "https://developer.android.com/tools/releases/platform-tools"
# (標題, 說明)。選單名稱依系統版本不同，所以兩套都提供
STEPS_ANDROID_TV = (
    ("開啟「設定」", "按遙控器上的設定鍵，或首頁右上角的齒輪 ⚙。"),
    ("進入「關於」", "設定 → 裝置偏好設定 → 關於\n（部分版本是：設定 → 系統 → 關於）"),
    ("開啟開發人員模式", "移到「版本號碼 / Android TV OS 版本」，連按 OK 鍵 7 次，\n"
                        "直到畫面顯示你已成為開發人員。"),
    ("開啟網路偵錯", "回上一層 → 開發人員選項 → 開啟「網路偵錯」。\n"
                    "沒有這一項時，開啟「USB 偵錯」。"),
)
STEPS_CHINA = (
    ("打开「设置」", "用遥控器进入电视的设置画面。"),
    ("找到「账号与安全」", "设置 → 账号与安全"),
    ("允许 ADB 调试", "把「ADB 调试」改成「允许」。\n"
                     "部分机型要先到「设置 → 关于」连按版本号 7 次。"),
)


def label(text: str, style: str = "") -> QLabel:
    widget = QLabel(text)
    widget.setWordWrap(True)
    if style:
        widget.setStyleSheet(style)
    return widget


def status_label() -> QLabel:
    widget = label("")
    widget.setTextInteractionFlags(Qt.TextSelectableByMouse)
    return widget


def show_status(widget: QLabel, kind: str, text: str) -> None:
    icon, color = {"ok": ("✅", "#1a7f37"), "bad": ("⚠️", "#b3261e"),
                   "wait": ("⏳", "gray")}[kind]
    widget.setStyleSheet(f"color:{color};")
    widget.setText(f"{icon} {text}")


def step_card(number: int, title: str, detail: str) -> QFrame:
    card = QFrame()
    card.setObjectName("card")
    card.setStyleSheet("#card { border:1px solid rgba(128,128,128,.4); border-radius:8px; }")
    row = QHBoxLayout(card)
    badge = QLabel(str(number))
    badge.setAlignment(Qt.AlignCenter)
    badge.setFixedSize(28, 28)
    badge.setStyleSheet("background:#ff6700; color:white; border-radius:14px; font-weight:bold;")
    row.addWidget(badge, 0, Qt.AlignTop)
    text = QVBoxLayout()
    text.addWidget(label(title, "font-weight:bold;"))
    text.addWidget(label(detail))
    row.addLayout(text, 1)
    done = QCheckBox("完成")
    row.addWidget(done, 0, Qt.AlignTop)
    return card


class Page(QWizardPage):
    def __init__(self, wizard: "SetupWizard", title: str, subtitle: str):
        super().__init__()
        self.owner = wizard
        self.setTitle(title)
        self.setSubTitle(subtitle)
        self.box = QVBoxLayout(self)


class WelcomePage(Page):
    def __init__(self, wizard):
        super().__init__(wizard, "歡迎使用電視遙控", "花幾分鐘完成設定，之後直接按「連線」即可。")
        for number, (title, detail) in enumerate((
                ("電視開機", "停在首頁最方便。"),
                ("連同一個網路", "電腦和電視要連同一台路由器，不要用訪客網路。"),
                ("拿好電視遙控器", "設定時需要在電視上操作。")), 1):
            self.box.addWidget(step_card(number, title, detail))
        self.box.addStretch()


class FindPage(Page):
    def __init__(self, wizard):
        super().__init__(wizard, "步驟 1：找到電視", "自動搜尋，找不到時也可以自己輸入 IP。")
        row = QHBoxLayout()
        self.found = QComboBox()
        self.found.activated.connect(lambda _i: self._pick())
        self.scan_button = QPushButton("🔍 搜尋")
        self.scan_button.clicked.connect(lambda _c=False: self.scan())
        row.addWidget(self.found, 1)
        row.addWidget(self.scan_button)
        self.box.addLayout(row)
        self.host = QLineEdit(wizard.window.host.text().partition(":")[0])
        self.host.setPlaceholderText("電視 IP，例如 192.168.31.50")
        self.host.textChanged.connect(lambda _t: self.completeChanged.emit())
        self.box.addWidget(self.host)
        self.status = status_label()
        self.box.addWidget(self.status)
        self.box.addWidget(label("電視 IP 也能在電視的「設定 → 網路」或路由器管理頁面查到。",
                                 "color:gray;"))
        self.box.addStretch()
        self.scanned = False

    def initializePage(self):
        if not self.scanned:
            self.scan()

    def scan(self):
        self.scanned = True
        self.scan_button.setEnabled(False)
        show_status(self.status, "wait", "搜尋中（約 5–15 秒）…")
        before = self.host.text()

        def done(devices):
            self.scan_button.setEnabled(True)
            tvs = [d for d in devices if d.is_tv]
            self.owner.devices = tvs
            self.found.clear()
            for device in tvs:
                self.found.addItem(device.label, device)
            if not tvs:
                show_status(self.status, "bad",
                            "沒找到電視。請確認電視開機且在同一個網路，或直接輸入 IP。")
                return
            index = next((i for i, d in enumerate(tvs) if d.ip == before), 0)
            self.found.setCurrentIndex(index)
            if self.host.text() == before:  # 使用者沒在打字才代入
                self.host.setText(tvs[index].ip)
            show_status(self.status, "ok", f"找到 {len(tvs)} 台電視")

        def failed(error):
            self.scan_button.setEnabled(True)
            show_status(self.status, "bad", str(error))

        self.owner.run(lambda: self.owner.window.discover(), done, failed)

    def _pick(self):
        device = self.found.currentData()
        if device:
            self.host.setText(device.ip)

    def isComplete(self):
        try:
            parse_host(self.host.text())
        except TVError:
            return False
        return True


class PairPage(Page):
    def __init__(self, wizard):
        super().__init__(wizard, "步驟 2：和電視配對",
                         "按「開始配對」，電視會顯示 6 碼配對碼。配對一次即可。")
        self.start_button = QPushButton("開始配對")
        self.start_button.clicked.connect(lambda _c=False: self.start())
        self.box.addWidget(self.start_button, 0, Qt.AlignLeft)
        row = QHBoxLayout()
        self.code = QLineEdit()
        self.code.setPlaceholderText("配對碼（0–9、A–F）")
        self.code.setMaxLength(6)
        self.code.setStyleSheet("font-size:24px; letter-spacing:6px; padding:6px;")
        self.code.textChanged.connect(self._code_changed)
        self.code.returnPressed.connect(self.submit_code)
        self.confirm = QPushButton("確認配對碼")
        self.confirm.clicked.connect(lambda _c=False: self.submit_code())
        row.addWidget(self.code, 1)
        row.addWidget(self.confirm)
        self.box.addLayout(row)
        self.status = status_label()
        self.box.addWidget(self.status)
        self.skip = QPushButton("略過配對 ▶")
        self.skip.setAutoDefault(False)  # 按 Enter 不能誤觸
        self.skip.clicked.connect(lambda _c=False: self.skip_pairing())
        self.box.addSpacing(12)
        self.box.addWidget(self.skip, 0, Qt.AlignLeft)
        self.box.addWidget(label("不配對就只能用 ADB 模式，下一步要開啟網路偵錯。", "color:gray;"))
        self.box.addStretch()
        self.skipped = False
        self.attempt = 0  # 取消後才回來的配對結果一律丟掉
        self.pairing = None  # 等待輸入配對碼中的連線
        self.paired_host = None
        self.busy = False

    def initializePage(self):
        host = self.owner.host()
        if self.paired_host != host:
            self.paired_host = None
            self._reset()
            show_status(self.status, "wait", f"電視 {host}。按「開始配對」。")

    def cleanupPage(self):  # 按「上一步」
        self.cancel()
        self._reset()

    def _reset(self):
        self.busy = False
        self.code.clear()
        self.code.setEnabled(False)
        self.confirm.setEnabled(False)
        self.start_button.setEnabled(True)
        self.skip.setEnabled(True)
        self.completeChanged.emit()

    def _code_changed(self, text):
        upper = text.upper()
        if upper != text:
            self.code.setText(upper)
        ready = len(upper) == 6 and all(c in "0123456789ABCDEF" for c in upper)
        self.confirm.setEnabled(ready and self.pairing is not None and not self.busy)

    def skip_pairing(self):
        self.cancel()
        self._reset()
        self.skipped = True
        self.completeChanged.emit()
        show_status(self.status, "wait", "已略過配對。要配對的話，再按「開始配對」。")
        self.owner.next()

    def cancel(self):
        self.attempt += 1
        tv, self.pairing = self.pairing, None
        if tv is not None:
            self.owner.window.submit(tv.disconnect)

    def _fail(self, error):
        self.cancel()
        self._reset()
        show_status(self.status, "bad", f"{error}\n請再按一次「開始配對」。")

    def _success(self, tv):
        self.pairing = None
        self.paired_host = tv.serial
        self.owner.window.submit(tv.disconnect)  # 精靈結束後由主視窗重新連線
        self._reset()
        self.start_button.setEnabled(False)
        self.skip.setEnabled(False)  # 配對好了就沒有略過的必要
        show_status(self.status, "ok", "配對完成！按「下一步」。")

    def start(self):
        if self.busy:
            return
        self.cancel()
        try:
            tv = self.owner.window.backends["remote"](self.owner.host())
        except TVError as e:
            show_status(self.status, "bad", str(e))
            return
        self.busy = True
        self.start_button.setEnabled(False)
        show_status(self.status, "wait", "連線到電視…")
        attempt = self.attempt

        def need_pairing(error):
            if not isinstance(error, NeedPairing):
                self._fail(error)
                return

            def waiting(_):
                self.busy = False
                self.pairing = tv
                self.code.setEnabled(True)
                self.code.setFocus()
                show_status(self.status, "wait", "請看電視畫面，輸入上面顯示的 6 碼配對碼。")

            self._run(attempt, tv, tv.start_pairing, waiting, self._fail)

        # 先直接連線：以前配對過就不用再輸入
        self._run(attempt, tv, tv.connect, lambda _: self._success(tv), need_pairing)

    def _run(self, attempt: int, tv, work, on_done, on_fail):
        def guard(callback):
            def inner(value):
                if attempt != self.attempt:  # 已經略過、返回或重新開始
                    self.owner.window.submit(tv.disconnect)
                    return
                callback(value)
            return inner

        self.owner.run(work, guard(on_done), guard(on_fail), cleanup=tv)

    def submit_code(self):
        tv = self.pairing
        if tv is None or self.busy or not self.confirm.isEnabled():
            return
        code = self.code.text()
        self.busy = True
        self.confirm.setEnabled(False)
        show_status(self.status, "wait", "確認中…")

        def pair():
            tv.finish_pairing(code)
            tv.connect()

        self._run(self.attempt, tv, pair, lambda _: self._success(tv), self._fail)

    def isComplete(self):
        return self.paired_host is not None or self.skipped


class DebugPage(Page):
    def __init__(self, wizard):
        super().__init__(wizard, "步驟 3：開啟網路偵錯（看電視畫面用）",
                         "只用遙控按鍵的話可以略過。照著做完一步就打勾。")
        tabs = QTabWidget()
        for title, steps in (("Android TV / Google TV", STEPS_ANDROID_TV),
                             ("中国版系统", STEPS_CHINA)):
            content = QWidget()
            column = QVBoxLayout(content)
            for number, (name, detail) in enumerate(steps, 1):
                column.addWidget(step_card(number, name, detail))
            column.addStretch()
            scroll = QScrollArea()
            scroll.setWidgetResizable(True)
            scroll.setFrameShape(QFrame.NoFrame)
            scroll.setWidget(content)
            tabs.addTab(scroll, title)
        self.box.addWidget(tabs)
        self.box.addWidget(label("⚠️ 網路偵錯開著時，同網路的其他裝置可以要求控制電視。"
                                 "只在信任的家用網路開啟，看到不認識的授權視窗請按拒絕。",
                                 "color:#b26a00;"))


class AdbPage(Page):
    def __init__(self, wizard):
        super().__init__(wizard, "步驟 4：確認畫面功能",
                         "檢查電腦上的 adb 工具，再測試能不能抓到電視畫面。可以略過。")
        self.tool = status_label()
        self.box.addWidget(self.tool)
        row = QHBoxLayout()
        self.download = QPushButton("下載 adb（Google 官方頁面）")
        self.download.clicked.connect(
            lambda _c=False: QDesktopServices.openUrl(QUrl(ADB_DOWNLOAD)))
        self.choose = QPushButton("我已下載，選擇 adb 檔案…")
        self.choose.clicked.connect(lambda _c=False: self.choose_adb())
        row.addWidget(self.download)
        row.addWidget(self.choose)
        row.addStretch()
        self.box.addLayout(row)
        how = ("下載「SDK Platform-Tools for Windows」，解壓縮後選擇資料夾裡的 adb.exe。"
               if sys.platform == "win32" else
               "下載「SDK Platform-Tools for Mac」，解壓縮後選擇資料夾裡的 adb。\n"
               "用 Homebrew 的話：brew install android-platform-tools")
        self.how = label(how, "color:gray;")
        self.box.addWidget(self.how)
        self.test = QPushButton("📷 測試抓畫面")
        self.test.clicked.connect(lambda _c=False: self.run_test())
        self.box.addWidget(self.test, 0, Qt.AlignLeft)
        self.status = status_label()
        self.box.addWidget(self.status)
        self.box.addStretch()
        self.verified_host = None
        self.find_adb = find_adb
        self.port_open = port_open

    def initializePage(self):
        if self.verified_host != self.owner.host():
            self.verified_host = None
            self.status.clear()
        self.check_tool()

    def check_tool(self) -> bool:
        try:
            path = self.find_adb()
        except TVError:
            show_status(self.tool, "bad", "電腦上還沒有找到 adb 工具")
            found = False
        else:
            show_status(self.tool, "ok", f"已找到 adb：{path}")
            found = True
        for widget in (self.download, self.choose, self.how):
            widget.setVisible(not found)
        self.test.setEnabled(found)
        return found

    def choose_adb(self):
        path, _ = QFileDialog.getOpenFileName(self, "選擇 adb 檔案")
        if not path:
            return
        try:
            save_adb_path(path)
        except TVError as e:
            show_status(self.status, "bad", str(e))
            return
        self.status.clear()
        self.check_tool()

    def adb_address(self) -> str:
        host = self.owner.host()
        return next((d.address for d in self.owner.devices
                     if d.ip == host and d.adb_port), host)

    def run_test(self):
        try:
            tv = self.owner.window.backends["adb"](self.adb_address())
        except TVError as e:
            show_status(self.status, "bad", str(e))
            return
        host = self.owner.host()
        self.test.setEnabled(False)
        show_status(self.status, "wait",
                    "測試中… 電視跳出「允許偵錯」視窗時，請勾「一律允許」再按允許。")
        probe = self.port_open

        def work():
            ip, _, port = tv.serial.partition(":")
            if not probe(ip, int(port or ADB_PORT), 3.0):
                raise TVError("電視的偵錯埠沒有開。請回上一步開啟「網路偵錯」；"
                              "已經開啟的話，把電視重新開機再試。")
            tv.connect()
            tv.screenshot()

        def done(_):
            self.test.setEnabled(True)
            self.verified_host = host
            show_status(self.status, "ok", "成功抓到電視畫面！")
            self.completeChanged.emit()

        def failed(error):
            self.test.setEnabled(True)
            show_status(self.status, "bad",
                        f"{error}\n如果電視有授權視窗，允許後再按一次「測試抓畫面」。")

        self.owner.run(work, done, failed)


class SoundPage(Page):
    """安裝（或更新）電視端的聲音傳送小程式，並確認收得到聲音。整步都可以略過。"""

    hint = Signal(object, str)  # 背景執行緒回報進度

    def __init__(self, wizard):
        super().__init__(wizard, "步驟 5：電視聲音（選用）",
                         "想在電腦聽電視聲音才需要。電視要 Android 10 以上，並完成上一步。")
        self.box.addWidget(label(
            "會在電視安裝「tv 聲音傳送」（很小）。它只擷取正在播放的聲音，不使用麥克風，"
            "聲音只透過 ADB 傳出。\n測試時要在電視上用遙控器按「允許」；正在播放的節目請保持有聲音。"))
        row = QHBoxLayout()
        self.check = QPushButton("🔄 檢查電視")
        self.check.clicked.connect(lambda _c=False: self.run_check())
        self.install = QPushButton("⬇ 安裝到電視")
        self.install.clicked.connect(lambda _c=False: self.run_install())
        self.test = QPushButton("🔊 測試聲音")
        self.test.clicked.connect(lambda _c=False: self.run_test())
        for button in (self.check, self.install, self.test):
            row.addWidget(button)
        row.addStretch()
        self.box.addLayout(row)
        self.status = status_label()
        self.box.addWidget(self.status)
        self.box.addStretch()
        self.hint.connect(self._hint, Qt.QueuedConnection)
        self.host_shown = None
        self.verified_host = None
        self.cancel_event: threading.Event | None = None  # 非 None 代表有工作在跑
        self.version: int | None = None
        self._buttons(None)

    def initializePage(self):
        host = self.owner.host()
        if self.host_shown != host:
            self.host_shown, self.verified_host = host, None
            self.status.clear()
            self._buttons(None)
        # 上一步確認過 ADB 才自動檢查，免得一翻到這頁電視就跳授權視窗
        if self.verified_host is None and self.owner.adb.verified_host == host:
            self.run_check()

    def cleanupPage(self):  # 按「上一步」
        self.cancel()

    def cancel(self):
        event, self.cancel_event = self.cancel_event, None
        if event is not None:
            event.set()
            self.status.clear()
            self._buttons(None)

    def _buttons(self, version, busy: bool = False):
        """version：None 代表不知道或沒安裝。"""
        ready = version is not None and version >= audio.REQUIRED_VERSION
        self.check.setEnabled(not busy)
        self.install.setText("⬆ 更新電視上的版本" if version and not ready else "⬇ 安裝到電視")
        self.install.setEnabled(not busy and not ready)
        self.test.setEnabled(not busy and ready)
        self.version = version

    def _start(self, message: str, work, on_done):
        """在背景連上 ADB 後做一件事；取消或換電視後的結果一律丟掉。"""
        if self.cancel_event is not None:
            return
        try:
            tv = self.owner.window.backends["adb"](self.owner.adb.adb_address())
        except TVError as e:
            show_status(self.status, "bad", str(e))
            return
        event = self.cancel_event = threading.Event()
        version = self.version
        self._buttons(version, busy=True)
        show_status(self.status, "wait", message)

        def job():
            tv.connect()
            return work(tv, event)

        def done(result):
            if event is self.cancel_event:
                self.cancel_event = None
                on_done(result)

        def failed(error):
            if event is self.cancel_event:
                self.cancel_event = None
                self._buttons(version)
                show_status(self.status, "bad", str(error))

        self.owner.run(job, done, failed)

    def run_check(self):
        def done(version):
            self._buttons(version)
            if version is None:
                show_status(self.status, "wait", "電視上還沒安裝。按「安裝到電視」。")
            elif version < audio.REQUIRED_VERSION:
                show_status(self.status, "wait", "電視上是舊版。按「更新」，更新後要重新同意。")
            else:
                show_status(self.status, "ok", "電視上已安裝最新版。按「測試聲音」。")

        self._start("檢查電視…（跳出「允許偵錯」時請按允許）",
                    lambda tv, _e: audio.installed_version(tv), done)

    def run_install(self):
        def done(_):
            self._buttons(audio.REQUIRED_VERSION)
            show_status(self.status, "ok", "安裝完成。按「測試聲音」。")

        self._start("安裝中…（電視若跳出安裝確認，請按允許）",
                    lambda tv, _e: audio.install(tv), done)

    def run_test(self):
        host, factory = self.owner.host(), self.owner.window.sound_factory

        def done(peak):
            self._buttons(audio.REQUIRED_VERSION)
            self.verified_host = host
            if peak:
                show_status(self.status, "ok", "成功收到電視聲音！在主畫面勾「即時聲音」就能聽。")
            else:
                show_status(self.status, "bad",
                            "連線正常，但收到的是靜音。請確認節目正在出聲；"
                            "有些 App 不允許聲音被擷取。")

        self._start("開啟聲音中…",
                    lambda tv, event: audio.probe(
                        tv, lambda text: self.hint.emit(event, text), event, factory), done)

    def _hint(self, event, text: str):
        if event is self.cancel_event:
            show_status(self.status, "wait", text)


class DonePage(Page):
    def __init__(self, wizard):
        super().__init__(wizard, "設定完成", "按「完成」後會自動連線到電視。")
        self.summary = label("")
        self.box.addWidget(self.summary)
        self.box.addStretch()

    def initializePage(self):
        w = self.owner
        paired = w.pair.paired_host is not None
        screen = w.adb.verified_host == w.host()
        self.summary.setText("\n".join((
            f"電視 IP：{w.host()}",
            f"遙控按鍵配對：{'✅ 已完成' if paired else '— 已略過'}",
            f"電視畫面（ADB）：{'✅ 已確認' if screen else '— 尚未確認，之後可重開精靈設定'}",
            f"電視聲音：{'✅ 已確認' if w.sound.verified_host == w.host() else '— 已略過'}",
            "", "之後可隨時按主畫面的「🧭 設定精靈」重新設定。")))


class SetupWizard(QWizard):
    def __init__(self, window):
        super().__init__(window)
        self.window = window
        self.devices = []
        self.closed = False
        self.pool = QThreadPool(self)
        self.pool.setMaxThreadCount(2)
        self.setWindowTitle("設定精靈")
        # 要有標題列和關閉鈕，隨時關得掉
        self.setWindowFlags(Qt.Dialog | Qt.CustomizeWindowHint | Qt.WindowTitleHint
                            | Qt.WindowCloseButtonHint)
        self.setWizardStyle(QWizard.ModernStyle)
        self.setOption(QWizard.NoCancelButton, False)  # macOS 預設會把「稍後再說」藏起來
        QShortcut(QKeySequence.Close, self).activated.connect(self.reject)  # ⌘W / Ctrl+W
        self.setMinimumSize(640, 680)
        for button, text in ((QWizard.NextButton, "下一步 ▶"), (QWizard.BackButton, "◀ 上一步"),
                             (QWizard.FinishButton, "完成"), (QWizard.CancelButton, "稍後再說")):
            self.setButtonText(button, text)
        self.find = FindPage(self)
        self.pair = PairPage(self)
        self.adb = AdbPage(self)
        self.sound = SoundPage(self)
        for page in (WelcomePage(self), self.find, self.pair, DebugPage(self),
                     self.adb, self.sound, DonePage(self)):
            self.addPage(page)
        self.finished.connect(self._finished)
        self.currentIdChanged.connect(self._page_changed)

    def _page_changed(self, _id):
        if self.currentPage() is not self.sound:
            self.sound.cancel()

    def host(self) -> str:
        return self.find.host.text().strip().partition(":")[0]

    def run(self, work, on_done, on_fail, cleanup=None):
        """背景執行；精靈已經關掉時不再更新畫面，並關掉遺留的連線。"""
        def guard(callback):
            def inner(value):
                if self.closed:
                    if cleanup is not None:
                        self.window.submit(cleanup.disconnect)
                    return
                callback(value)
            return inner

        self.window.submit(work, guard(on_done), guard(on_fail), pool=self.window.wizard_pool)

    def _finished(self, result):
        self.closed = True
        self.pair.cancel()
        self.sound.cancel()
        paired = self.pair.paired_host is not None
        screen = self.adb.verified_host == self.host()
        adb_address = self.adb.adb_address()
        self.window.wizard_finished(
            result == QWizard.Accepted, self.host(),
            "remote" if paired or not screen else "adb",
            adb_address, paired or screen)
