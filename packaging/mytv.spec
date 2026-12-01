# PyInstaller 設定：一次產出桌面版和手機代理程式（Mac、Windows 共用）
import os
import sys
from pathlib import Path

from PyInstaller.utils.hooks import collect_data_files, collect_submodules

ROOT = Path(SPECPATH).parent
VERSION = os.environ.get("APP_VERSION", "").lstrip("v") or "0.0.0"
MAC = sys.platform == "darwin"

hidden = collect_submodules("zeroconf") + ["pyaxmlparser.resources.public"]
data = collect_data_files("pyaxmlparser")

# 桌面版的即時聲音要把小程式裝到電視上；沒先建置的話，打包版會缺這個功能
TV_AUDIO = ROOT / "Android" / "tvaudio" / "build" / "outputs" / "apk" / "debug" / "tvaudio-debug.apk"
tv_audio = [(str(TV_AUDIO), ".")] if TV_AUDIO.is_file() else []
if not tv_audio:
    print("注意：沒有 tvaudio-debug.apk，打包版無法安裝即時聲音小程式")

# ---------- 桌面版 ----------
desktop = Analysis(
    [str(ROOT / "desktop" / "tv_gui.py")],
    pathex=[str(ROOT / "common"), str(ROOT / "desktop")],
    datas=data + tv_audio, hiddenimports=hidden, excludes=["tkinter"],
)
desktop_exe = EXE(
    PYZ(desktop.pure), desktop.scripts, [], exclude_binaries=True,
    name="MyTVRemote", console=False, upx=False,
)
desktop_files = COLLECT(desktop_exe, desktop.binaries, desktop.datas,
                        name="MyTVRemote", upx=False)
if MAC:
    BUNDLE(
        desktop_files, name="MyTVRemote.app", bundle_identifier="local.mytvcontrol.remote",
        version=VERSION,
        info_plist={
            "CFBundleDisplayName": "小米電視遙控",
            "NSHighResolutionCapable": True,
            # macOS 15 起，找電視需要「區域網路」權限
            "NSLocalNetworkUsageDescription": "用來在家用網路上尋找並控制你的電視。",
            "NSBonjourServices": ["_androidtvremote2._tcp", "_googlecast._tcp",
                                  "_adb._tcp", "_adb-tls-connect._tcp"],
        },
    )

# ---------- 手機版（Mac / Windows 上的代理程式 + 網頁） ----------
phone = Analysis(
    [str(ROOT / "phone" / "agent.py")],
    pathex=[str(ROOT / "common"), str(ROOT / "phone"), str(ROOT / "phone" / "web")],
    datas=data + [(str(ROOT / "phone" / "web" / "static"), "static")],
    hiddenimports=hidden + ["server"], excludes=["tkinter", "PySide6"],
)
phone_exe = EXE(
    PYZ(phone.pure), phone.scripts, [], exclude_binaries=True,
    name="MyTVPhone", console=True, upx=False,
)
COLLECT(phone_exe, phone.binaries, phone.datas, name="MyTVPhone", upx=False)
