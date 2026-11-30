"""在區域網路找 Android TV：mDNS 廣播 + 連接埠檢查。可單獨執行：python discover.py"""
from __future__ import annotations

import ipaddress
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


@dataclass
class Device:
    ip: str
    name: str = ""
    model: str = ""
    services: set = field(default_factory=set)
    adb_port: int | None = None  # None 代表沒找到開著的偵錯埠

    @property
    def score(self) -> int:
        """越高越像電視。Cast 裝置也可能是音箱，所以單獨出現時分數很低。"""
        text = f"{self.name} {self.model}".lower()
        return (4 * ("remote" in self.services)
                + 3 * any(k in text for k in ("mitv", "mi tv", "小米电视", "小米電視"))
                + 2 * (self.adb_port is not None)
                + ("cast" in self.services))

    @property
    def is_tv(self) -> bool:
        return self.score >= 2

    @property
    def address(self) -> str:
        """可以直接填進 IP 欄位的字串。"""
        if self.adb_port in (None, ADB_PORT):
            return self.ip
        return f"{self.ip}:{self.adb_port}"

    @property
    def label(self) -> str:
        title = " / ".join(x for x in (self.name, self.model) if x) or "未知裝置"
        status = "可用 ADB" if self.adb_port else "未偵測到 ADB"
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
    return sorted(devices.values(),
                  key=lambda d: (-d.score, ipaddress.IPv4Address(d.ip)))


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
    return sorted(devices, key=lambda d: (-d.score, ipaddress.IPv4Address(d.ip)))


if __name__ == "__main__":
    print("本機 IP:", ", ".join(local_ips()) or "找不到")
    for d in discover(print):
        print(("電視  " if d.is_tv else "其他  ") + d.label, sorted(d.services))
    print("搜尋完成")
