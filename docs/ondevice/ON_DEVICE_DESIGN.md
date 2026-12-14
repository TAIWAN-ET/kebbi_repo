# 單機模式（不需電腦）：在 Kebbi CPU 上做動作分析與動作庫配對

> 2026-12-10。對應規格書 v0.6／v0.7 的「動作庫即時配對」目標流程（4.1／4.2），**部署改成全部在 Kebbi 上**。
> 程式：`app/src/main/java/com/example/myapplication/ondevice/`（純 Java 核心）、`ondevice/android/`（MediaPipe、畫面）。
> 入口：App 首頁綠色按鈕「單機模式（不需電腦）」。電腦端（PC Offload）流程完全保留，作為基準線（FR-17）。

## 0. 和規格書衝突的地方（要改規格）

| 規格 | 原文 | 單機模式 | 建議改法 |
|---|---|---|---|
| v0.6 NFR-7／v0.7 NFR-9 | Kebbi 端不執行姿態模型 | Kebbi 跑 MediaPipe Pose **Lite** | 改成「Kebbi 端只執行 Lite 等級姿態模型；單幀推論 P95 ≤ 【待量測後訂】ms」 |
| v0.6 4.3／v0.7 4.4 部署 | 電腦運算、Kebbi 執行 | 一支 APK 全包 | 部署圖改成單節點；電腦端降為「基準線與評測」 |
| v0.7 1.6 範圍 | 電腦端運算與 HTTP／USB 傳輸 | 舞蹈／互動都不經網路 | FR-20／FR-21 改列為基準線功能 |

## 1. 流程

```
舞蹈模式（離線先分析，再同步播放）
  選影片 → 抽幀（預設 200 ms）→ MediaPipe Pose Lite（VIDEO 模式、縮到 320 px）→ PoseFeature
        → 快取 CSV（第二次播放不用重算）
  音軌 → 100 Hz 音量包絡 → BpmEstimator（沒有音軌退回動作能量）→ 放慢倍率
  PlausibilityGate（攔截）→ MotionMatcher（動作庫配對）→ DanceTimelinePlanner（實測馬達模型排時間）
        → DanceScript → 既有 DanceScriptPlayer 播放，影片用同一個時間零點、同倍率播放

互動模式（即時）
  前鏡頭 → 每 150 ms 取「最新一幀」（處理不完就丟，不排隊）→ Pose Lite（256 px）
        → 攔截 → MotionPredictor（往前預測「推論時間 + 起動延遲」）→ 剪枝後配對 → 立刻送馬達
```

| 規格需求 | 類別 | 做法 |
|---|---|---|
| FR-3／FR-4 動作庫、限位 | `KeyPoseLibrary`、`KebbiHardware` | 分肢體（頭 99、每隻手 1030 個姿勢，共 2159）。在實測限位內等距掃描，排除模擬碰撞姿勢 |
| FR-5 起訖、銜接 | `KeyPose.transitionMs` | 動作＝起點姿勢→終點姿勢；時長與速度由實測轉速表在執行時算，不必存 N² 個轉換 |
| FR-6 配對 | `MotionMatcher` | 成本＝上臂方向夾角 + 0.5×彎肘差 + 轉換時間 + 換姿勢遲滯（防抖） |
| FR-7 剪枝 | `MotionPredictor` + 方向索引 | 只掃「預測方向 ± 半徑」的格子；半徑上限＝人體角速度上限 × 時間 |
| FR-8 攔截 | `PlausibilityGate` | 超過人體上限的跳變保持前值；連續 2 幀一致才承認（不誤殺真的快動作，NFR-8） |
| FR-9 回退 | `MotionMatcher` | 距離 > 45°（手）／18°（頭）或輸入無效 → 這個肢體不送指令 |
| FR-11 犧牲清單 | `ModeConfig.sacrificed()` | 畫面上與報告中逐條列出 |
| FR-12 雙模式 | `OnDeviceActivity` | 狀態機：待機／分析中／舞蹈播放／互動／量測 |
| FR-13 BPM、放慢 | `BpmEstimator`、`planWithRate` | BPM > 110 就放慢；馬達跟不上的段數 > 15% 再放慢，最慢 0.83 倍（≈ NFR-2 的 1.2） |
| FR-16 依馬達模型排時間 | `DanceTimelinePlanner` | 和 `pc/retime.py` 同規則：送出＝舞者開始動 − 起動延遲；來不及就置中縮時 |
| NFR-1 決策延遲 | `LatencyStats` | 每次決策計時，畫面與 json 報告中位數／P95 |
| NFR-10 安全 | `KebbiHardware.clampHard` + 既有 `DanceScriptPlayer` 夾位 | 互動速度上限 120°/s；播放中拒絕互動與歸位 |
| NFR-11 碰撞 | `CollisionGuard` | 單臂（下垂又內收、往後又內收）建庫時排除；雙臂胸前交叉在配對時避開 |

## 2. 用到的先前測試結果

| 數字 | 來源 | 用在哪 |
|---|---|---|
| 起動延遲 M1–M10：143–208 ms；連續指令 35 ms；10 顆同時約 140 ms | `motor_response.json`、`measure_latency.py`、`bench_summary.md` | 送出時間提前量、互動預測時間 |
| 指令速度 → 實際轉速表；M1/M2/M7/M9 在 120 以上飽和 | `motor_response.json`（規格 v0.7 表 B-1） | 指令速度反查；飽和馬達的指令上限 120 |
| 肩 X（M5/M9）< 31°/s 失速 | 同上 `stallBelow` | 指令速度下限 35 |
| 限位：頭上下 -20～18、肩 Y -200～27、肩 X -3～81、肩 Z -85～5、肘 -80～0 | `RobotMapper`（表 B-2） | 硬夾位 |
| M1 -20、M3/M7 -85 模擬碰撞；ArmSSquare 下臂相交 36.6 mm | `bench_summary.md`、`motion_summary.md` | 動作庫再退一步：頭 ≥ -16、肩 Z ≥ -75；雙臂交叉規則 |
| 手動單顆 60°/s 上限 | `ScriptServer /motor` | 沿用（單機模式沒有手動單顆指令） |

## 3. CPU 可行性：哪些已證明、哪些還沒

**已證明（PC / CI，`OnDevicePipelineBenchTest`）**：配對本身很便宜。

| 項目 | PC（x86 JVM）結果 |
|---|---|
| 建動作庫 | ~5 ms（App 啟動做一次，不占儲存） |
| 決策（攔截＋預測＋配對），全部遍歷 2159 個 | 中位數 0.23 ms，P95 0.36 ms |
| 決策，剪枝後（平均比較 675 個） | 中位數 0.07 ms，P95 0.12 ms |
| 剪枝後結果與全部遍歷相同 | 989 / 989（隨機 500 個姿勢） |

就算 Kebbi 的 CPU 比 PC 慢 20～50 倍，配對也只有幾 ms，遠低於 NFR-1 建議的 33 ms。**瓶頸是姿態模型與影片解碼，不是配對。**

**還沒證明，必須在實機量（【待量測】）**：

| # | 問題 | 怎麼量 | 判定門檻（建議） |
|---|---|---|---|
| 1 | Pose Lite 在 Kebbi CPU 上單幀推論多久？ | 單機模式 →「效能量測」→ `ondevice_bench.json` 的 `pose[].inferMs` | 互動：P95 ≤ 抽幀間隔 − 20 ms（150 ms 間隔 → ≤ 130 ms），否則改 200～250 ms 間隔 |
| 2 | 影片解碼 `OPTION_CLOSEST` 多慢？是不是「6 倍」的主因？ | 同上 `decodeFullResMs`；舞蹈模式報告 `pose.decodeMs` | 若解碼 > 推論，下一步改 MediaCodec 循序解碼 |
| 3 | 舞蹈模式機上分析要片長的幾倍？ | `dance_report.json` 的 `pose.realtimeFactor` | 只影響第一次（之後讀快取）；> 3 倍時建議先在空檔分析 |
| 4 | GPU delegate 在 Kebbi 上能不能用、快多少？ | 勾「GPU」再量測 | 失敗會自動退回 CPU，報告的 `delegate` 欄寫實際用的 |
| 5 | 姿態模型與馬達同時跑時，SDK 指令會不會被拖慢（CPU 搶不到）？ | 互動模式畫面的「一拍」時間；`/trace` 或 `station.py watch` 看馬達反應 | 一拍 P95 ≤ 抽幀間隔 |
| 6 | 記憶體：MediaPipe + 影片解碼 + Unity 臉是否 OOM？ | `deviceJson.maxHeapMB`、logcat | 不崩潰 |
| 7 | 互動模式的端到端延遲（人動 → 機器人動） | webcam 同時拍人與 Kebbi（`station.py watch`） | ≤ 300 ms 可接受（推論 ~100 + 起動 ~140 + 取樣 ~75） |
| 8 | 舞蹈模式動作與影片的時間差（NFR-3） | `camera_check.py`／錄影 | 中位數 ≤ 150 ms |
| 9 | 攔截門檻（720°/s 等）會不會誤殺 | 播放後看 `matching.gateRejected` / `gateRecovered` | 依實際舞蹈影片的角速度 P99 調（附錄 F #3） |
| 10 | 碰撞規則是否足夠 | 實機慢速（把 `liveSpeedCap` 降到 60）跑互動模式 | 無碰撞 |

**實機量測步驟**（測試站那台電腦）：

```bash
python3 station.py deploy claude/project-thread-nzhlhj       # 安裝
python3 station.py adb shell am start -n com.taiwanet.kebbilink/com.example.myapplication.ondevice.android.OnDeviceActivity
# 在 Kebbi 上：選影片 → 效能量測（勾/不勾 GPU 各一次）→ 舞蹈模式 → 互動模式
python3 station.py adb pull /sdcard/Android/data/com.taiwanet.kebbilink/files/ondevice_bench.json out/
python3 station.py adb pull /sdcard/Android/data/com.taiwanet.kebbilink/files/dance_report.json out/
python3 station.py logcat 5                                   # tag: OnDevice、OnDeviceBench、PoseEngine
```

## 4. 為什麼這樣設計（針對弱 CPU、10 GB）

- **分肢體動作庫**：整身 10 顆馬達一起建庫是三個肢體相乘（上千萬），分開是相加（~2000），配對成本可忽略。
- **配對在「上臂方向」空間比，不在馬達角度比**：同一個方向可能有多組馬達解（肩 Z/Y/X 互相補），比方向才不會因為解不同被判成不像；做不到的方向（例如往正後方）自動落到最近能做到的姿勢。
- **MediaPipe VIDEO 模式**：追蹤成功時不跑人體偵測器，比 IMAGE 模式省。
- **先縮圖**：模型輸入本來就是 256，原始影像先縮小省複製與縮放。
- **互動只處理最新一幀**：處理不完就丟，延遲不會累積。
- **舞蹈模式離線分析 + 快取**：即時性犧牲在「第一次分析」，播放時只剩排好的腳本，CPU 幾乎不用。
- **儲存**：模型 5.8 MB（已在 APK），動作庫啟動時算、不存檔，快取 CSV 每分鐘影片約 40 KB。

## 5. 已知限制／下一步

- 內建 46 支 NUWA 動作還沒放進動作庫（v0.7 1.3 的種子之一）：需要把 `/motion` 取樣的軌跡匯出成檔案後加成「片段型」條目；目前只有姿勢型條目。
- 頭部仍用 2D 規則（鼻子相對肩中心），和基準線一樣。
- 臉部表情沒有接進單機模式（互動模式列為犧牲項目）。
- 相似度評測（FR-18）、與基準線的統一評測（FR-19）還沒做；可以拿 `dance_report.json` 與同一支影片的 PC 腳本比對。
- 碰撞規則是從模擬結果歸納的門檻，不是完整的幾何碰撞檢查。
- Android 部分只通過 CI 編譯，**沒有在實機上跑過**。
