"""在區域網路找 Android TV：mDNS 廣播 + 連接埠檢查。可單獨執行：python discover.py"""
from __future__ import annotations

import ipaddress
import re
import socket
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field

ADB_PORT = 5555
REMOTE_PORT = 6466  # Android TV Remote v2

SERVICES = {
    "_androidtvremote2._tcp.local.": "remote",
    "_googlecast._tcp.local.": "cast",
    "_adb._tcp.local.": "adb",
    "_adb-tls-connect._tcp.local.": "adb-wireless",  # 無線偵錯，埠號不固定
}


# ---------- 判斷是不是電視：名稱和型號的字樣 ----------
def _pattern(*words: str) -> re.Pattern:
    """英文字要前後不是字母才算（避免 "atvise" 這類誤中），中文直接比對。"""
    parts = [rf"(?<![a-z]){w}(?![a-z])" if w.isascii() else w for w in words]
    return re.compile("|".join(parts))


# 明講自己是電視或電視盒
TV_WORDS = _pattern("tv", "mitv", "smarttv", "androidtv", "googletv", "tvbox", "television",
                    "电视", "電視")
# 電視專用的產品系列名，比公司名可靠
TV_SERIES = _pattern("bravia", "aquos", "viera", "shield", "chromecast", "mibox", "mi box")
# 做電視的品牌；這些公司也做別的東西，所以分數給得低
TV_BRANDS = _pattern("sony", "tcl", "hisense", "philips", "sharp", "panasonic", "toshiba", "skyworth",
                     "haier", "changhong", "konka", "coocaa", "benq", "kolin", "heran", "chimei",
                     "sampo", "infocus", "xiaomi", "redmi", "nvidia", "vizio",
                     "小米", "創維", "创维", "海信", "康佳", "長虹", "长虹", "禾聯", "奇美", "歌林", "聲寶")
SPEAKER_WORDS = _pattern("speaker", "soundbar", "nest mini", "nest audio", "home mini", "google home",
                         "cast group", "audio", "音箱", "音響", "音响", "喇叭")
PHONE_WORDS = _pattern("phone", "iphone", "ipad", "pixel [0-9]+[a-z]?", "galaxy", "redmi note",
                       "手機", "手机")
CAST_VIDEO = 0x01  # Cast 廣播的 ca 欄位：第 0 位元代表能輸出影像


@dataclass
class Device:
    ip: str
    name: str = ""
    model: str = ""
    services: set = field(default_factory=set)
    adb_port: int | None = None  # None 代表沒找到開著的偵錯埠
    cast_caps: int | None = None  # None 代表沒有這項資訊

    def evaluate(self) -> tuple[int, list[str]]:
        """回傳 (分數, 理由)。分數越高越像電視。"""
        text = f"{self.name} {self.model}".lower().replace("_", " ")
        score, reasons = 0, []

        def add(points, reason):
            nonlocal score
            score += points
            reasons.append(f"{reason} {points:+d}")

        remote = "remote" in self.services
        if remote:  # 只有 Android TV / Google TV 有這個服務
            add(6, "有 Android TV 遙控服務")
        # 無線偵錯手機也會開，單獨出現不能當證據
        if self.adb_port == ADB_PORT or "adb" in self.services:
            add(2, "開著 ADB 偵錯埠")
        if TV_WORDS.search(text):
            add(3, "名稱或型號含電視字樣")
        if TV_SERIES.search(text):
            add(3, "電視產品系列")
        elif TV_BRANDS.search(text):
            add(1, "電視品牌")
        speaker = False
        if "cast" in self.services:
            add(1, "支援投放")
            if self.cast_caps is not None:
                if self.cast_caps & CAST_VIDEO:
                    add(2, "投放可輸出畫面")
                else:
                    speaker = True
                    add(-6, "投放只有聲音")
        # 有遙控服務就一定是電視，使用者取的名字（例如「喇叭旁的電視」）不能否定它
        if not remote:
            if SPEAKER_WORDS.search(text) and not speaker:
                add(-8, "看起來是音響")
            if PHONE_WORDS.search(text):
                add(-8, "看起來是手機")
        return score, reasons

    @property
    def score(self) -> int:
        return self.evaluate()[0]

    @property
    def reasons(self) -> list[str]:
        return self.evaluate()[1]

    @property
    def is_tv(self) -> bool:
        return self.score >= 2

    @property
    def can_remote(self) -> bool:
        return "remote" in self.services

    @property
    def supported(self) -> bool:
        """這套程式控制得了：要有遙控服務或 ADB。非 Android 的電視兩個都沒有。"""
        return self.can_remote or self.adb_port is not None

    @property
    def confidence(self) -> str:
        score = self.score
        return "很像電視" if score >= 8 else "可能是電視" if score >= 4 else "不確定"

    @property
    def rank(self) -> tuple:
        """排序用：控制得了的優先，再比分數。"""
        return (not (self.is_tv and self.supported), -self.score, ipaddress.IPv4Address(self.ip))

    @property
    def address(self) -> str:
        """可以直接填進 IP 欄位的字串。"""
        if self.adb_port in (None, ADB_PORT):
            return self.ip
        return f"{self.ip}:{self.adb_port}"

    @property
    def label(self) -> str:
        title = " / ".join(x for x in (self.name, self.model) if x) or "未知裝置"
        if not self.supported:
            status = "無法控制：沒有 Android TV 遙控服務或 ADB"
        else:
            status = f"{self.confidence}・" + ("可用 ADB" if self.adb_port else "未偵測到 ADB")
        return f"{self.address}　{title}（{status}）"


def local_ips() -> list[str]:
    """本機在家用網路上的 IPv4（開 VPN 時預設路由可能不是家裡，所以也查網卡）。"""
    found = []
    for interface in ("en0", "en1") if sys.platform == "darwin" else ():
        try:
            out = subprocess.run(["ipconfig", "getifaddr", interface], capture_output=True,
                                 text=True, timeout=3).stdout.strip()
        except (OSError, subprocess.TimeoutExpired):
            continue
        found.append(out)
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))  # UDP connect 不會送出封包，只用來查預設網卡
            found.append(s.getsockname()[0])
    except OSError:
        pass
    if sys.platform == "win32":  # 開 VPN 時，主機名稱查詢可以找到家用網卡
        try:
            found.extend(socket.gethostbyname_ex(socket.gethostname())[2])
        except OSError:
            pass
    result = []
    for ip in found:
        try:
            address = ipaddress.IPv4Address(ip)
        except ValueError:
            continue
        if address.is_private and not address.is_loopback and ip not in result:
            result.append(ip)
    return result


def port_open(ip: str, port: int, timeout: float = 1.0) -> bool:
    try:
        with socket.create_connection((ip, port), timeout=timeout):
            return True
    except OSError:
        return False


def browse_mdns(seconds: float = 4.0) -> list[tuple[str, str, str, int, dict]]:
    """回傳 (類型, ip, 服務名稱, 埠號, TXT 屬性)。"""
    from zeroconf import IPVersion, ServiceBrowser, ServiceStateChange, Zeroconf

    names: set[tuple[str, str]] = set()

    def on_change(zeroconf, service_type, name, state_change):
        if state_change is not ServiceStateChange.Removed:
            names.add((service_type, name))

    results = []
    zc = Zeroconf(ip_version=IPVersion.V4Only)
    try:
        browser = ServiceBrowser(zc, list(SERVICES), handlers=[on_change])
        time.sleep(seconds)
        browser.cancel()
        for service_type, name in sorted(names):
            info = zc.get_service_info(service_type, name, timeout=1500)
            if not info:
                continue
            props = {k.decode(errors="replace"): v.decode(errors="replace")
                     for k, v in info.properties.items() if v is not None}
            instance = name[: -len(service_type) - 1]
            for ip in info.parsed_addresses(IPVersion.V4Only):
                results.append((SERVICES[service_type], ip, instance, info.port, props))
    finally:
        zc.close()
    return results


def scan_ports(own_ips: list[str]) -> list[tuple[str, int]]:
    """檢查本機所在 /24 網段哪些主機開著 ADB 或遙控埠。"""
    targets = []
    for own in own_ips:
        for host in ipaddress.ip_network(f"{own}/24", strict=False).hosts():
            if str(host) not in own_ips:
                targets.extend((str(host), port) for port in (ADB_PORT, REMOTE_PORT))
    targets = list(dict.fromkeys(targets))
    with ThreadPoolExecutor(max_workers=64) as pool:
        opened = pool.map(lambda t: port_open(*t), targets)
        return [t for t, ok in zip(targets, opened) if ok]


def merge(mdns: list, ports: list) -> list[Device]:
    """依 IP 合併兩種結果，最像電視的排最前面。"""
    devices: dict[str, Device] = {}
    for kind, ip, instance, port, props in mdns:
        device = devices.setdefault(ip, Device(ip))
        device.services.add(kind)
        if kind == "cast":  # fn=顯示名稱、md=型號，最適合給人看
            device.name = props.get("fn") or device.name or instance
            device.model = props.get("md") or device.model
            if props.get("ca", "").isdigit():
                device.cast_caps = int(props["ca"])
        elif kind == "remote":
            device.name = device.name or instance
        elif kind == "adb" and device.adb_port is None:
            device.adb_port = port
        elif kind == "adb-wireless" and device.adb_port != ADB_PORT:
            device.adb_port = port
    for ip, port in ports:
        device = devices.setdefault(ip, Device(ip))
        if port == ADB_PORT:
            device.adb_port = ADB_PORT
        elif port == REMOTE_PORT:
            device.services.add("remote")
    return sorted(devices.values(), key=lambda d: d.rank)


def discover(log=lambda msg: None) -> list[Device]:
    own = local_ips()
    if not own:
        raise OSError("找不到家用網路 IP，請確認 Mac 已連上 Wi-Fi")
    with ThreadPoolExecutor(max_workers=2) as pool:
        mdns_job = pool.submit(browse_mdns)
        port_job = pool.submit(scan_ports, own)
        results, errors = [], []
        for title, job in (("mDNS 搜尋", mdns_job), ("連接埠掃描", port_job)):
            try:
                results.append(job.result())
            except Exception as e:  # 其中一種失敗時，另一種結果仍可用
                log(f"⚠ {title}失敗：{e}")
                results.append([])
                errors.append(e)
    if len(errors) == 2:
        raise OSError(f"搜尋失敗：{errors[0]}")
    devices = merge(*results)
    # 只靠 mDNS 找到的電視，再單獨確認一次 ADB 埠（整段掃描偶爾會漏）
    for device in devices:
        if device.is_tv and device.adb_port is None and port_open(device.ip, ADB_PORT, 2.0):
            device.adb_port = ADB_PORT
    return sorted(devices, key=lambda d: d.rank)


if __name__ == "__main__":
    print("本機 IP:", ", ".join(local_ips()) or "找不到")
    for d in discover(print):
        print(("電視  " if d.is_tv else "其他  ") + d.label)
        print(f"      分數 {d.score}：" + "、".join(d.reasons or ["沒有任何電視特徵"]))
    print("搜尋完成")
