# 小米電視遙控

| 資料夾 | 內容 |
|---|---|
| `desktop/` | 桌面版（Python + Qt） |
| `phone/` | 手機版：Mac 代理程式 `agent.py`、截圖 `screen.py`、網頁與中繼伺服器 `web/` |
| `common/` | 兩版共用：電視控制、搜尋、巨集（只改這一份） |

以下指令都在專案根目錄執行。

```bash
.venv/bin/pip install -r requirements.txt
```

桌面版：

```bash
.venv/bin/python desktop/tv_gui.py
```

手機版（同一個 Wi-Fi）：

```bash
.venv/bin/python phone/agent.py --local
```

自我測試：

```bash
.venv/bin/python selftest.py
```

部署到 Render 使用根目錄的 `render.yaml`，只會部署 `phone/web/`。

## 首次設定

桌面版第一次啟動會自動開啟「設定精靈」：找電視 → 配對 → 開啟網路偵錯教學 → 測試抓畫面。
之後可按主畫面的「🧭 設定精靈」重新開啟。

## Android App「tv 控制器」（`Android/`）

Kotlin + Jetpack Compose，Android 8.0 以上。手機直接連電視，不需要電腦：按鍵走 Android TV 遙控協定，
電視畫面和 App 清單走 ADB（電視需開啟網路偵錯）。配對和巨集存在手機上，和電腦版分開。

用 Android Studio 開啟 `Android/` 資料夾，或用指令（需要 JDK 17 以上和 Android SDK）：

```bash
cd Android && ./gradlew testDebugUnitTest assembleDebug
```

APK 在 `Android/app/build/outputs/apk/debug/app-debug.apk`。
要簽正式版，CI 設定 secrets：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。

## 打包

| 平台 | 指令 | 產出（`release/`） |
|---|---|---|
| macOS | `bash build_To_Mac.sh` | `mytv-desktop-mac-*.zip`、`mytv-phone-mac-*.zip` |
| Windows | `build_To_Win.bat` | `mytv-desktop-windows-x64.zip`、`mytv-phone-windows-x64.zip` |

只能打包自己所在的平台。需要 Python 3.11 以上。

## 自動建置與發佈（GitHub Actions）

`.github/workflows/build.yml`：推到 `main`、開 PR 或手動執行時，會在 Mac（Apple 晶片、Intel）和 Windows 測試並打包，
成品在該次執行的 Artifacts。推送版本標籤才會發佈到 Releases 給人下載：

```bash
git tag v1.0.0
git push origin v1.0.0
```

## 巨集腳本語法（三個版本相同）

| 寫法 | 意思 |
|---|---|
| `up` `down` `left` `right` `enter` `back` `home` … | 按鍵 |
| `down*3` | 重複 3 次 |
| `wait:5` | 等 5 秒 |
| `open:com.greenhill.taiwan_news_yt` | 開啟 App（套件名稱分大小寫；也可接網址） |

範例：`open:com.greenhill.taiwan_news_yt wait:8 down enter`。開 App 後要用 `wait:` 等它載入。
有開網路偵錯時用 ADB 開啟；否則用遙控協定，不一定開得起來。
