# Kebbi 測試站（kebbi_station）

在接著 Kebbi 的這台 Linux 電腦上：選 GitHub 分支 → 取得 APK → adb 安裝啟動 → 截圖 / 錄影 / webcam / logcat 監看。
只用 Python 標準函式庫，不開任何網路服務。遠端操作就是透過 Claude Code Remote Control 叫 Claude 在這台電腦跑指令。

```bash
cd <repo>/pc/kebbi_station   # 這台電腦上是 ~/桌面/csie_project/kebbi_station
python3 station.py branches                      # 分支列表 + CI 狀態 + 是否已有 APK
python3 station.py deploy claude/project-thread-p7nrp2   # 取得→安裝→啟動→log→截圖（電腦連線版）
python3 station.py deploy master --app=solo      # 機上獨立版 kebbi-solo.apk，會先停掉電腦連線版
python3 station.py deploy ./kebbi-solo.apk       # 直接裝手上的 APK（照檔案判斷是哪個 App）
python3 station.py status                        # 連線、電量、前景畫面、App 版本
python3 station.py shot                          # Kebbi 螢幕截圖
python3 station.py record 10                     # Kebbi 螢幕錄影 10 秒（看表情/畫面）
python3 station.py cam                           # webcam 拍 Kebbi 本體（看手臂/頭的馬達動作）
python3 station.py camrec 60                     # webcam 錄影 60 秒：cam.avi + 每幀時間 frames.csv
python3 station.py camrec 60 --screen            # 同時錄 Kebbi 螢幕（screen.mp4）
python3 station.py watch 20 0.5                  # 20 秒內每 0.5 秒同時拍螢幕+webcam，檔名是相對時間
python3 station.py logcat 5                      # 5 秒後抓 App 的 log
python3 station.py adb shell input tap 500 310   # 任何 adb 指令（這個例子是按 Play Dance）
python3 station.py stop                          # 停止 App
```

## 兩個 App

| `--app` | App | 套件 | release 上的檔名 |
|---|---|---|---|
| `link`（預設） | 電腦連線版 | `com.taiwanet.kebbilink` | `kebbi.apk` |
| `solo` | 機上獨立版 | `com.taiwanet.kebbisolo` | `kebbi-solo.apk` |

`get`、`deploy`、`install` 用 `--app` 選要哪一個。兩個 App 都會控制馬達與臉，所以 `deploy` 會先停掉另一個。
`launch`、`stop`、`logcat` 可以寫 `launch solo`，沒寫就用上次 `deploy` 的 App；`status` 兩個都會列。
獨立版的鏡頭與表情測試用 `solo/testing/kebbi_test.py`（說明在 `solo/docs/testing.md`）。

輸出都在 `out/`，APK 快取在 `cache/`。

## APK 從哪裡來（`--source=auto` 依序嘗試）

1. `cache`：之前抓過同一個 commit 就直接用。
2. `release`：CI 每次推送都會把兩個 APK 發佈到這個分支自己的 release：master 是 `kebbi-latest`，`claude/project-thread-*`、`claude/build-apk-*` 是 `kebbi-br-<分支名去掉 claude/>`。release 裡的 `build-info.txt` 寫著是哪個 commit 編的，和分支最新的 commit 一樣才下載（不需要登入）。
3. `artifact`：這個 commit 有成功的 CI，但 release 已經被更新的 commit 蓋掉 → 下載 CI artifact。**GitHub 規定要登入**：這台電腦跑過 `gh auth login` 就會自動借用；或把 token 存到 `~/.kebbi_station/github_token`。
4. `local`：在這台電腦用 gradlew 編譯（下載原始碼 zip，不需要 git）。第一次會下載 Gradle、Android SDK 36、相依套件（約 1–2 GB，十幾分鐘），SDK 裝在 `~/.kebbi_station/android-sdk`。

只有 master、`claude/build-apk-*`、`claude/project-thread-*` 會觸發 CI；其他分支要走本機編譯。

## 對時

`watch` 的檔名是從開始算的秒數（毫秒精度），螢幕和 webcam 同一組時間，可以拿來比對「指令送出 → 馬達真的動」的延遲。
webcam（C270）第一幀要等幾秒，實際約 10 fps；螢幕截圖每張約 0.3–0.5 秒，所以 `watch` 間隔建議 ≥ 0.5 秒。
要更細的動作時間，用 `camrec`：webcam 約 30 fps 錄成 `cam.avi`，`frames.csv` 有每一幀的電腦時間（`pc_ms`，和 Python 的 `time.monotonic()` 同一個時鐘，來自驅動程式）
與換算好的 Kebbi 時間（`kebbi_ms`，和 App 事件用的 `SystemClock.elapsedRealtime()`、`/proc/uptime` 同一個時鐘），可以直接對 App log 裡的時間。
`--screen` 同時錄的 `screen.mp4` 裡沒有開機時間，只在 `info.json` 記下開始錄的大概時間（誤差數百毫秒），要精確對時請看 webcam 拍到的螢幕。
換臉延遲有現成的量法：`solo/testing/kebbi_test.py faces --webcam`。

測試站本身的測試：`python3 -m unittest discover pc/kebbi_station`（不需要 Kebbi 和網路）。
