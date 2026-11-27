# Kebbi 測試站（kebbi_station）

在接著 Kebbi 的這台 Linux 電腦上：選 GitHub 分支 → 取得 APK → adb 安裝啟動 → 截圖 / 錄影 / webcam / logcat 監看。
只用 Python 標準函式庫，不開任何網路服務。遠端操作就是透過 Claude Code Remote Control 叫 Claude 在這台電腦跑指令。

```bash
cd <repo>/pc/kebbi_station   # 這台電腦上是 ~/桌面/csie_project/kebbi_station
python3 station.py branches                      # 分支列表 + CI 狀態 + 是否已有 APK
python3 station.py deploy claude/project-thread-p7nrp2   # 取得→安裝→啟動→log→截圖
python3 station.py status                        # 連線、電量、前景畫面、App 版本
python3 station.py shot                          # Kebbi 螢幕截圖
python3 station.py record 10                     # Kebbi 螢幕錄影 10 秒（看表情/畫面）
python3 station.py cam                           # webcam 拍 Kebbi 本體（看手臂/頭的馬達動作）
python3 station.py watch 20 0.5                  # 20 秒內每 0.5 秒同時拍螢幕+webcam，檔名是相對時間
python3 station.py logcat 5                      # 5 秒後抓 App 的 log
python3 station.py adb shell input tap 500 310   # 任何 adb 指令（這個例子是按 Play Dance）
python3 station.py stop                          # 停止 App
```

輸出都在 `out/`，APK 快取在 `cache/`。

## APK 從哪裡來（`--source=auto` 依序嘗試）

1. `cache`：之前抓過同一個 commit 就直接用。
2. `release`：GitHub Actions 最後一次成功的編譯剛好是這個分支的最新 commit → 下載 `kebbi-latest` release（不需要登入）。
3. `artifact`：這個 commit 有成功的 CI，但不是最後一次 → 下載 CI artifact。**GitHub 規定要 token**：把一個只有 `Actions: read` 權限的 fine-grained token 存到 `~/.kebbi_station/github_token`。
4. `local`：在這台電腦用 gradlew 編譯（下載原始碼 zip，不需要 git）。第一次會下載 Gradle、Android SDK 36、相依套件（約 1–2 GB，十幾分鐘），SDK 裝在 `~/.kebbi_station/android-sdk`。

只有分支名稱符合 `claude/build-apk-*` 或 `claude/project-thread-*` 才會觸發 CI；其他分支（例如 master）要走本機編譯。

## 對時

`watch` 的檔名是從開始算的秒數（毫秒精度），螢幕和 webcam 同一組時間，可以拿來比對「指令送出 → 馬達真的動」的延遲。
webcam（C270）第一幀要等幾秒，實際約 10 fps；螢幕截圖每張約 0.3–0.5 秒，所以 `watch` 間隔建議 ≥ 0.5 秒。
要更細的動作時間，用 `record`（Kebbi 螢幕）或之後加 webcam 錄影。
