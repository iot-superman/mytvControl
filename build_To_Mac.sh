#!/usr/bin/env bash
# 在 Mac 上打包：產生 release/ 裡的兩個 zip。用法：bash build_To_Mac.sh
set -euo pipefail
cd "$(dirname "$0")"

[ "$(uname -s)" = "Darwin" ] || { echo "這個腳本只能在 macOS 執行" >&2; exit 1; }
PYTHON="${PYTHON:-python3}"
"$PYTHON" -c 'import sys; sys.exit(sys.version_info < (3, 11))' \
  || { echo "需要 Python 3.11 以上" >&2; exit 1; }
export PYTHONUTF8=1
ARCH="$(uname -m)"   # arm64 = Apple 晶片；x86_64 = Intel

echo "== 1/4 準備打包環境"
"$PYTHON" -m venv .venv-build
PY=.venv-build/bin/python
"$PY" -m pip install -q --upgrade pip
"$PY" -m pip install -q -r requirements.txt -r packaging/requirements-build.txt

echo "== 2/4 打包"
rm -rf build dist release
"$PY" -m PyInstaller --noconfirm --clean --log-level WARN \
  --distpath dist --workpath build packaging/mytv.spec

echo "== 3/4 檢查打包結果"
dist/MyTVRemote.app/Contents/MacOS/MyTVRemote --self-check
dist/MyTVPhone/MyTVPhone --self-check

echo "== 4/4 壓縮"
mkdir -p release
ditto -c -k --keepParent dist/MyTVRemote.app "release/mytv-desktop-mac-$ARCH.zip"
ditto -c -k --keepParent dist/MyTVPhone "release/mytv-phone-mac-$ARCH.zip"
ls -lh release
echo "完成"
