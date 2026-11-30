@echo off
rem Build on Windows. Output: two zip files in release\
rem Keep this file ASCII only: cmd.exe misreads UTF-8 Chinese text.
setlocal
cd /d "%~dp0"
set PYTHONUTF8=1
if "%PYTHON%"=="" set PYTHON=python

%PYTHON% -c "import sys; sys.exit(sys.version_info < (3, 11))"
if errorlevel 1 (
  echo Python 3.11 or newer is required. https://www.python.org/downloads/
  goto :fail
)

echo == 1/4 Preparing build environment
%PYTHON% -m venv .venv-build || goto :fail
set VPY=.venv-build\Scripts\python.exe
%VPY% -m pip install -q --upgrade pip || goto :fail
%VPY% -m pip install -q -r requirements.txt -r packaging\requirements-build.txt || goto :fail

echo == 2/4 Packaging
if exist build rmdir /s /q build
if exist dist rmdir /s /q dist
if exist release rmdir /s /q release
%VPY% -m PyInstaller --noconfirm --clean --log-level WARN --distpath dist --workpath build packaging\mytv.spec || goto :fail

echo == 3/4 Checking the packaged programs
start "" /wait dist\MyTVRemote\MyTVRemote.exe --self-check
if errorlevel 1 goto :fail
dist\MyTVPhone\MyTVPhone.exe --self-check
if errorlevel 1 goto :fail

echo == 4/4 Compressing
mkdir release
powershell -NoProfile -Command "$ErrorActionPreference='Stop'; Compress-Archive -Path 'dist\MyTVRemote' -DestinationPath 'release\mytv-desktop-windows-x64.zip'" || goto :fail
powershell -NoProfile -Command "$ErrorActionPreference='Stop'; Compress-Archive -Path 'dist\MyTVPhone' -DestinationPath 'release\mytv-phone-windows-x64.zip'" || goto :fail
dir release
echo Done.
exit /b 0

:fail
echo Build FAILED.
exit /b 1
