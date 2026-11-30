## 下載哪一個？

| 你的電腦 | 桌面版 | 手機版（電腦上執行，手機用瀏覽器操作） |
|---|---|---|
| Mac（Apple 晶片 M1 以上） | `mytv-desktop-mac-arm64.zip` | `mytv-phone-mac-arm64.zip` |
| Mac（Intel） | `mytv-desktop-mac-x86_64.zip` | `mytv-phone-mac-x86_64.zip` |
| Windows 64 位元 | `mytv-desktop-windows-x64.zip` | `mytv-phone-windows-x64.zip` |

**Android 手機（8.0 以上）**：下載 `.apk`，直接安裝 App「tv 控制器」。手機直接連電視，不需要電腦。
安裝時要允許「安裝不明應用程式」。目前是 debug 簽章版：裝新版若提示簽章衝突，要先解除安裝舊版（配對和巨集要重設）。

解壓縮後：桌面版開 `MyTVRemote`，手機版開資料夾裡的 `MyTVPhone`。

## 第一次開啟會出現安全警告
這些程式**沒有付費的開發者簽章**。只從本專案的 Releases 頁面下載，可用 `SHA256SUMS.txt` 核對檔案。

- **macOS**：先開一次，被擋下後到「系統設定 → 隱私權與安全性」，按「仍要打開」。
  較舊的 macOS 可以按住 Control 點程式，再選「打開」。系統詢問區域網路權限時請按允許。
- **Windows**：SmartScreen 出現時按「其他資訊 → 仍要執行」。防火牆詢問時，只勾「私人網路」。

## 需要什麼
- 電腦和 Android TV 在同一個網路。桌面版第一次開啟會有「設定精靈」帶你配對。
- 要看電視畫面：電視開啟網路偵錯，電腦另外下載 Google 的 SDK Platform-Tools（adb），精靈裡有連結。
