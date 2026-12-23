# 測試鏡頭分析與表情辨識

測試工具在電腦上執行，用 adb（USB 或 Wi-Fi）把照片、影片送進 Kebbi，讓 APK 用正式的模型分析，再把結果收回來算準確率與延遲、產生報告。**測試時馬達不會動。**

**目前狀態：** 工具用假的 adb 測過，分析流程在電腦上用同樣的模型跑過，**還沒有接過真的 Kebbi，也還沒有準確率數字**，因為手上沒有標記好的表情照片。

## 女媧 SDK 查到的結果

| 需求 | 女媧 SDK | 我們的做法 |
|---|---|---|
| 找到臉的位置 | Camera SDK 1.1 的 `FACE_DETECTION`、`FACE_TRACK`，支援 AIR-H202 | 用自己的模型 |
| 認出是誰、年齡、性別 | `FACE_RECOGNITION`，要先在 Kebbi 登錄家庭成員 | 不需要 |
| 臉部表情 | **沒有**。文件列出的結果欄位是位置、信心、名字、年齡、性別 | MediaPipe Face Landmarker，算出五種表情 |
| 人體骨架 | **沒有** | MoveNet 或 MediaPipe Pose Lite |
| 取得鏡頭畫面 | **沒有**，只回文字結果，或拍一張照片存檔 | 直接用 Android 的 Camera2 |
| 換 Kebbi 的臉 | `playFaceAnimation(名稱)`；舊的 `playUnityFace` 已標為淘汰 | 新版的臉用 `playFaceAnimation`，舊版用 `playMotion` |

因此主流程用自己的模型，女媧 Camera SDK 只放進測試項目當對照。官方文件沒有說明女媧的相機服務和 App 自己開鏡頭能不能同時進行，所以另外做了 `--together` 測試。

來源：[Camera SDK](https://developer-docs.nuwarobotics.com/sdk/NuwaCameraSDK.html)、[NuwaRobotAPI](https://developer-docs.nuwarobotics.com/sdk/javadoc/reference/com/nuwarobotics/service/agent/NuwaRobotAPI.html)、[UnityFaceManager](https://developer-docs.nuwarobotics.com/sdk/javadoc/reference/com/nuwarobotics/service/facecontrol/UnityFaceManager.html)，2026-12-22 查閱。

## 準備

1. 電腦安裝 [adb](https://developer.android.com/tools/releases/platform-tools)，接上 Kebbi，`adb devices` 看得到裝置。用 Wi-Fi 的話先執行 `adb connect <Kebbi 的 IP>:5555`。
2. `adb install -r kebbi-solo.apk`
3. `pip install -r solo/testing/requirements.txt`

相機權限由工具自動授予。

## 第一次建議的順序

```bash
cd solo/testing
python kebbi_test.py info                     # 模型、鏡頭、女媧服務版本
python kebbi_test.py bench                    # 各步驟耗時
python kebbi_test.py faces                    # 四個臉部動畫名稱是否存在，會存截圖
python kebbi_test.py faces --webcam --repeat 3   # 同上，再用 webcam 拍螢幕量換臉延遲（見下面「量換臉延遲」）
python kebbi_test.py camera --seconds 20      # 站到鏡頭前；Kebbi 螢幕會顯示骨架與表情分數
python kebbi_test.py nuwa --together          # 女媧 Camera SDK，以及和自己開鏡頭會不會衝突
```

`faces` 說動畫看不出來時，換別的名稱試：`--names 名稱1,名稱2`。確定後改 `solo/library/build_library.py` 的 `faces` 再重建動作庫。

## 量換臉延遲

舞蹈時換臉要提早送出（`FaceTrack.LEAD_MS`，目前 200 ms 是猜的），提早多少要看 Kebbi 從收到指令到臉真的變了要多久。
Kebbi 的螢幕錄影（screenrecord）沒有記錄開機時間，對不上 App 的事件，所以改用電腦的 webcam 對著 Kebbi 的螢幕拍：

```bash
python kebbi_test.py faces --webcam --repeat 3                 # 預設第 0 台 webcam；Linux 也可以寫 /dev/video0
python kebbi_test.py faces --webcam --repeat 3 --roi 120,40,400,260   # 只看 webcam 畫面中 Kebbi 螢幕的範圍
```

- webcam 要拍得到整個 Kebbi 螢幕，固定好不要動，旁邊也不要有人走動。有 `--roi`（640×480 畫面裡的 x,y,寬,高）最穩，範圍可以先用測試站的 `station.py cam` 拍一張來量。
- 每一幀換成 Kebbi 的時間後，和 App 送出換臉（`face_start` 事件）的時間比。報告有每個動畫名稱 × API 的「開始變」與「變到一半」的中位數；`LEAD_MS` 建議用「變到一半」的中位數。
- 判斷方式：以播放前 2 秒多的畫面當基準（包含眨眼的起伏），播放後畫面和基準差多少。明顯的變化持續 0.3 秒以上才算看得出來，眨眼不算。
- 準確度約一幀（30 fps 約 33 ms）加上對時誤差（約 10 ms）。Linux 上幀的時間來自驅動程式；其他系統用取到幀的當下，會偏晚約一幀，報告會註明。量到的包含 Kebbi 螢幕本身的顯示延遲，也就是看的人真正看到的時間。
- 播放中工具會截 Kebbi 螢幕判斷動畫有沒有播，截圖在送出換臉 0.6 秒之後才開始，應該不會拖慢換臉；若量到的延遲接近 600 ms，要另外確認。
- webcam 畫面可能拍到人，所以預設不存；加 `--keep` 會存每次播放的「基準｜變化最大」對照圖。
- `kebbi_slim.ps1` 會停掉 facepresenter 服務，精簡前、後各量一次。

## 量準確率

照片依表情放進子資料夾，資料夾名稱就是正確答案：

```
data/faces/
  neutral/  happy/  surprised/  angry/  sad/
  none/     沒有人的照片，用來量誤判
```

```bash
python kebbi_test.py images data/faces                      # 照片直接送進模型：只看辨識能力
python kebbi_test.py screen data/faces                      # 照片全螢幕顯示在電腦上，用 Kebbi 真的鏡頭看：加上鏡頭、光線與反應時間
python kebbi_test.py camera --expect happy --seconds 15     # 真人對著鏡頭微笑
python kebbi_test.py video dance.mp4 --compare-pc           # 影片分析速度，以及和電腦算的差多少
```

每種表情建議至少 20 張、不同的人與光線。做 `screen` 時讓電腦螢幕佔滿 Kebbi 的視野。
`screen` 的反應時間包含電腦螢幕的顯示延遲，通常是數十毫秒。

沒有 Kebbi 時加 `--pc`，會在電腦上用同樣的模型與同一份表情分數程式跑 `images`、`video`、`screen`（需要 JDK）。這時的耗時是電腦的，`screen` 也沒有真的鏡頭。

## 一次跑完並檢查是否達標

```bash
python kebbi_test.py suite suite.json
```

格式見 [suite.example.json](../testing/suite.example.json)。`input` 是相對於清單檔的路徑，`limits` 是 `[下限, 上限]`，`null` 表示不限。範例裡的門檻是起始建議，還沒有實機數據支持，量過一次後再調整。

結束代碼：0 完成且達標、1 有指標沒達標、2 測試本身失敗。

## 結果

每次存在 `solo/testing/out/<時間>/`：

| 檔案 | 內容 |
|---|---|
| `report.md` | 每個項目的指標、是否達標、混淆矩陣、答錯的照片 |
| `result.json` | 同樣的內容，給程式讀 |
| `<項目>/events.jsonl` | 每一幀的關鍵點、表情分數、時間 |
| `<項目>/crash.txt` | App 當掉時的錯誤紀錄 |

看報告時要注意：

- **沒看到臉算答錯**，所以答對的比例低時，先看「看到臉的比例」。
- 各表情張數不同時，看「各表情答對比例的平均」（`balancedAccuracy`）。
- **穩定後的表情**才是機器人真正換臉的依據，它會忽略一閃而過的結果。一開始是 neutral，3 秒看不到臉也會回到 neutral，因此 neutral 照片的這個數字會偏高。
- 延遲從鏡頭曝光算起。鏡頭沒有提供可用的時間時，以 50 ms 估計。

## 隱私

- 照片與影片只在電腦與 Kebbi 之間經由 adb 傳送。測完預設從 Kebbi 刪除，電腦上整理過的副本也會刪除；加 `--keep` 才保留。
- 結果不含影像，但含臉部數值與照片的檔名。
- `nuwa` 預設不開認人。加 `--recognition` 時，結果會含家庭成員的名字、年齡與性別。
- `solo/testing/out/` 不會進 git。自己的照片請放在 repo 外面，或放在已排除的 `solo/testing/data/`。

## 運作方式

電腦把輸入放進 App 資料夾的 `tests/<編號>/in/`，用 `am start --es mode test --es case …` 啟動，讀取逐行寫出的 `events.jsonl`，等 `report.json` 出現。失敗也會寫 `report.json`，App 當掉則由電腦發現並抓錯誤紀錄。Kebbi 不開任何網路埠。

兩邊的時間以 `/proc/uptime` 對齊，和 App 記錄事件用的是同一個時鐘；取八次來回中最快的一次，誤差約為來回時間的一半。

| 檔案 | 內容 |
|---|---|
| `testing/kebbi_test.py` | 指令與測試項目 |
| `testing/devices.py` | adb 與電腦兩種執行環境 |
| `testing/metrics.py`、`report.py` | 指標與報告 |
| `testing/webcam.py` | webcam 拍 Kebbi 螢幕、換臉延遲的計算 |
| `testing/fake_adb.py`、`test_kebbi_test.py` | 工具本身的測試：`python -m unittest discover solo/testing` |
| `app/…/VisionTest.java`、`NuwaCameraTest.java`、`FaceAnimationTest.java` | APK 內的測試項目 |
