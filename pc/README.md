# PC 端分析工具（PC Offload）

在電腦上把舞蹈影片轉成 `dance_script.json`，再交給 Kebbi 播放。
Kebbi 上不用再跑 MediaPipe。

```
影片 ─► extract_pose.py (Python + MediaPipe)
          ├─ pose_landmarks.csv         normalized 座標
          └─ pose_world_landmarks.csv   world 公制座標
     ─► extract_face.py (MediaPipe Face Landmarker，用姿態框出頭部)
          └─ face_blendshapes.csv       52 個臉部 blendshape 分數
     ─► DanceScriptGenerator (Java，直接重用 App 的程式碼)
          PoseIO → 平滑 → PoseAnalyzer → RobotMapper → DanceScriptBuilder   → steps（馬達）
          FaceIO → FaceExpressionAnalyzer → FaceScriptBuilder → KebbiFaceMap → faces（換臉）
     ─► dance_script.json   ← 送給 Kebbi 的檔案
```

## 第一次安裝

需要 Python 3.12（MediaPipe 目前還不支援 3.13）和 JDK 17 以上。
`make_dance.py` 會依序到 `JAVA_HOME`、`~/.gradle/jdks`、Android Studio 內建 JBR 去找 JDK，通常不用另外設定。

```bash
cd pc
py -3.12 -m venv .venv
.venv/Scripts/python -m pip install -r requirements.txt
```

## 產生腳本

```bash
.venv/Scripts/python make_dance.py ../video_push/37421255165-1-192.mp4 --max-seconds 20
```

輸出在 `pc/out/<影片檔名>/`。常用參數：

| 參數 | 說明 |
|---|---|
| `--max-seconds N` | 只分析前 N 秒 |
| `--interval 200` | 取樣間隔（毫秒），預設和 App 相同 |
| `--name xxx` | 腳本內的舞蹈名稱 |
| `--skip-extract` | 沿用上次的 CSV，只重跑映射（調 `RobotMapper` 參數時用，幾秒就好）；沒有臉部 CSV 時仍會跑臉部辨識 |
| `--no-face` | 不做臉部表情辨識，腳本裡沒有換臉事件 |

## 依實機馬達重排時間（retime.py）

`make_dance.py` 最後一步會自動跑 `retime.py`：`DanceScriptGenerator` 產生的腳本假設馬達「一收到指令就照指定速度轉」，
實機不是（`sim/motor_response.json`，`motor_bench.py` 實測）：靜止起動要 145~210 ms、連續指令約 35 ms，
指令速度和實際轉速也不一樣。`retime.py` 逐顆馬達重算送出時間和指令速度，讓機器人和舞者在同一段時間內轉動；
馬達最快也來不及的動作會置中在舞者的動作時間上，下一拍要反方向時縮小幅度；角度夾在實機到得了的範圍。

- `dance_script.json`：重排後的腳本（送給 Kebbi 的就是這份，格式不變，App 不用改；每顆馬達有自己的送出時間，步數會變多）
- `dance_script.raw.json`：重排前的原始腳本
- `--no-retime`：不重排；`--lead-ms 20`：實機看起來還是慢時，整體再提早 20 ms

單獨使用 / 只看評估：

```bash
python retime.py out/<影片檔名>/dance_script.raw.json --out out/<影片檔名>/dance_script.json
python retime.py out/<影片檔名>/dance_script.raw.json --eval-only
python -m pytest tests            # 或 python tests/test_retime.py
```

印出的「時間差」是馬達模型算出的動作比影片晚幾毫秒，用的是「延遲＋實測轉速」的運動學模型，
不是 PyBullet 也不是實機；上實機後請用 `camera_check.py` 再量一次。重新量過馬達（`motor_bench.py` →
`sim/motor_model.py fit`）之後重跑 `make_dance.py ... --skip-extract` 就會套用新的數字。

另外，離線分析的平滑改成往前、往後各濾一次（零相位）。原本只往前濾一次，動作會比影片晚大約一個取樣間隔。

## 物理模擬（MuJoCo）

`sim/mujoco_sim.py` 是 `sim/pybullet_sim.py` 的 MuJoCo 版，輸出同樣格式的 `sim_result.json`（`camera_check.py`、`report/build_report.py` 可直接用）。
差別：模型直接從 repo 裡的官方 3D 模型 `report/kebbi.glb` 產生（`sim/build_mjcf.py`），不需要 repo 外的 `kebbi_3d_model/`；
`pip install mujoco` 在 Windows / Python 3.13 有現成 wheel，不用像 PyBullet 從原始碼編譯。

```bash
pip install mujoco "imageio[ffmpeg]"           # imageio 只有 --video 需要
python sim/build_mjcf.py                        # 只產生模型：sim/build/mjcf/kebbi.xml（可用 python -m mujoco.viewer 開來看）
python sim/mujoco_sim.py out/<影片檔名>/dance_script.json             # 無視窗，輸出 sim/sim_result.json
python sim/mujoco_sim.py out/<影片檔名>/dance_script.json --gui       # MuJoCo 視窗即時播放（macOS 要用 mjpython）
python sim/mujoco_sim.py out/<影片檔名>/dance_script.json --video out/<影片檔名>/sim.mp4
python sim/mujoco_sim.py ... --ideal            # 不套實機馬達模型（指令即時生效、照指令速度）
```

- 關節：10 顆馬達做成 hinge，限位用實機到得了的範圍（`build_urdf.py` 的 `REAL_LIMITS`），右臂 shoulder_x / shoulder_z 方向翻轉同 URDF
- 馬達：position 致動器（力矩上限 5 N·m，估計值）追一個設定點；設定點照 `sim/motor_response.json` 延遲 `delayMs`（連續指令 35 ms）
  後才開始動，並以實測的「指令 → 實際」轉速移向目標，和 PyBullet 版、`retime.py` 用同一份實測數字
- 自碰撞：零件間不產生接觸力，另用 `mj_geomDistance`（凸包）偵測身體 / 頭 / 左臂 / 右臂之間新出現、穿透超過 3 mm 的配對
- 質量、慣量、力矩上限官方沒公開，是估計值；Kebbi 不用平衡，影響的主要是馬達追設定點的那一點落後
- 測試：`python -m pytest tests/test_mujoco_sim.py`（沒裝 mujoco 會略過）

## 動作庫腳本（motion_script.json）

`make_dance.py` 產生 `dance_script.json` 的同時，會用動作庫（`app/.../motion/`，從 C:\kebbi 版移植）把同一份姿態
壓成 token 腳本，寫到同一個資料夾：

- `motion_script.json`：schema `kebbi.motion-script/v1`，每個 token 是「關節 + 動作原子 + 時間 + 參數」
- `motion_script.txt`：一行一個 token 的緊湊版，方便肉眼看，例如 `RIGHT_WRIST|CIRCLE|0-1000|r=0.348|...`

動作原子有 HOLD、CIRCLE、SWING、WAVE、RAISE、LOWER、TURN_L/R、NOD、SHAKE、LEAN_L/R、FREEFORM；
軌跡只有三條：左右手腕（相對肩中點、以肩寬為單位）和頭。規格見 `docs/motion/`。

**目前只輸出、不播放**：Kebbi 播的仍是 `dance_script.json`。token 要驅動馬達還需要一個把 token 展開成
`DanceScript` 步驟的轉換器（原本規劃的 `TokenRobotPlanner`）。動作庫自己的合成測試：

```bash
java -cp build/classes com.example.myapplication.motion.MotionSamplingVerify
```

## 認人 + 表情（v0_face）

`face_id/` 是 C:\kebbi 版的 PC 臉部分析：YuNet 偵測臉 → SFace 比對 gallery 認人 → FER+ 7 類表情，
輸出 `latest.json`（schema `kebbi.pc.result/1`）和畫好框的 `annotated.mp4`。
和上面 `extract_face.py`（MediaPipe blendshape → 換臉事件）是兩套，彼此獨立；這套多了「認人」。

```bash
cd face_id
python -m pip install -r requirements.txt
python run.py --list
python run.py --version v0_face --video ../../video_push/clip.mp4 --gallery gallery
```

- 模型（YuNet / SFace / FER+，約 75 MB）第一次執行自動下載到 `face_id/models/`，不進版控。
- gallery：`face_id/gallery/<人名>/01.jpg`，資料夾名稱就是顯示名稱（建議 ASCII），每人 1~5 張正面照，
  SFace cosine 門檻 0.363。沒給 gallery 時全部是 `Unknown`。gallery 有個人照片，不進版控。
- 新增分析版本：複製 `versions/_template` → `versions/v1_xxx`，改 `manifest.json` 與 `plugin.py`。
- 輸出在 `face_id/output/<版本>/`（不進版控）。

## 調參數

映射參數寫在 **App 的原始碼**，這裡是直接拿來編譯的，所以改一份兩邊都生效：

- 倍率、休息角度、馬達上限：`app/.../robot/RobotMapper.java`
- 死區、速度上下限：`app/.../robot/DanceScriptBuilder.java`

改完直接跑 `make_dance.py ... --skip-extract` 就好，不用重裝 APK。

## 臉部表情

`extract_face.py` 每個取樣點量一次臉（和姿態同一組 `time_ms`），第一次執行會自動下載
`face_landmarker.task`（約 3.7 MB）到 `pc/models/`。舞蹈影片的臉通常很小，所以先用姿態的臉部點框出頭部、
放大後再偵測，框不到才用整張畫面。

判斷規則和下面的換臉參數只有一份，在 `solo/core/.../FaceRules.java`（獨立版也用同一份），表情只分 5 種：
NEUTRAL、HAPPY、SURPRISED、ANGRY、SAD。判斷是用公開資料集（CREMA-D、RAVDESS）訓練的線性模型，
沒看過的演員上 5 類 balanced accuracy 0.52（FER+ 0.44），拿不準時判成 NEUTRAL（不換臉）。
量法與完整數字見 [docs/face/accuracy.md](../docs/face/accuracy.md)，重訓用 `face_fit.py`。

換臉時間（`app/.../robot/FaceScriptBuilder.java`，參數在 `FaceRules.java`，`KebbiFaceMap.java` 只是轉述）：

| 規則 | 參數 | 原因 |
|---|---|---|
| 新表情要連續出現才算 | `STABLE_MS` 500 | 過濾眨眼、說話嘴形、偵測雜訊 |
| 換臉後至少停留 | `HOLD_MS` 1200 | Kebbi 的臉是一段動畫，換太快只會一直閃 |
| 換臉時間＝表情**開始**出現的那一幀 | | 離線分析知道未來，不用等確認穩定才換 |
| 再提早送出 | `LEAD_MS` 200 | 機器人端的臉部服務 + 動畫過渡延遲（腳本整份先傳到機器人，Wi-Fi 延遲不影響對齊） |
| 看不到臉太久回預設臉 | `LOST_MS` 3000 | 轉身、遮擋時不要一直卡在某個表情 |

表情 → Kebbi 臉的名稱也在 `KebbiFaceMap.java`。**名稱還沒在實機上確認**（SDK 文件沒有臉部動畫清單），
改完重跑 `make_dance.py ... --skip-extract` 就好，不用重裝 APK。

量準確度 / 調門檻：照片依表情放在子資料夾（`happy/`、`surprised/`、`angry/`、`sad/`、`neutral/`），

```bash
.venv/Scripts/python eval_face.py <照片資料夾> --out out/face_eval.csv
java -cp build/classes com.example.myapplication.pc.FaceExpressionEval out/face_eval.csv
```

## 腳本格式

見 `app/.../io/DanceScriptIO.java` 的類別註解。每一步只列出「有變化的馬達」，
速度設成「在下一個取樣點之前剛好轉到」，播放端照 `t` 送出指令即可。

## 注意

- `stubs/` 裡是 `MainActivity` 和 `CameraTestActivity` 的空殼。App 的純 Java 類別為了 JavaDoc 連結
  import 了這兩個 Android 類別，PC 上要有空殼才編得過。只用在 PC 編譯，不會進 APK。
- 要讓 PC 端多用一個 App 類別，就把它加到 `make_dance.py` 的 `SHARED_SOURCES`。那個類別不能 import `android.*`。

## 傳給 Kebbi 播放

APK 上有 **播放腳本** 按鈕，並且一開 App 就會開啟 **Wi-Fi 遠端**。APK 由 GitHub Actions 編譯（Actions → Build debug APK → `kebbi-debug-apk`）。

**方法 A：USB（adb push）**

```bash
adb push out/<影片檔名>/dance_script.json /sdcard/Android/data/com.taiwanet.kebbilink/files/dance_script.json
```

然後在 Kebbi 上按「播放腳本」。每次按都會重新讀檔，換新腳本不用重開 App。

**方法 B：Wi-Fi（不用插線，建議）**

App 一開就會等電腦連線，畫面最上方的藍色框顯示 Kebbi 的 IP 與埠號（8765）。
Kebbi 和電腦要連**同一個 Wi-Fi**。以下指令都只用 Python 標準函式庫，IP 可以省略（自動搜尋）。

```bash
python kebbi_link.py find                                     # 找 Kebbi（UDP 8766 廣播）
python kebbi_link.py send out/<影片檔名>/dance_script.json --play
python kebbi_link.py status                                   # 狀態、播放到影片第幾毫秒
python kebbi_link.py stop / home
python sync_play.py auto out/<影片檔名>/dance_script.json <影片.mp4>   # 影片和 Kebbi 同步播放
python measure_latency.py                                     # 量 Wi-Fi、對時、馬達反應延遲
```

路由器擋廣播（公司 / 學校網路常見）時 `find` 會找不到，直接把畫面上的 IP 填進去即可，例如
`python kebbi_link.py status 192.168.1.50`。舊的 `send_script.py <IP> ...` 也照樣能用。

**影片同步怎麼做到的**（`sync_play.py`）：

1. 腳本整份先傳到 Kebbi，播放中不靠 Wi-Fi 一步一步送，所以 Wi-Fi 延遲不會一路累積
2. 對時：問 Kebbi 時鐘 20 次，取來回最快的一次，算出兩邊時鐘差（誤差 ≈ 最短來回時間的一半，家用 Wi-Fi 通常幾毫秒）
3. 選幾秒後（`--delay`，預設 3 秒）當影片 t=0，用 `/play?at=` 告訴 Kebbi；Kebbi 先擺好第一個姿勢，時間到才開始
4. 瀏覽器開一頁播放影片，在同一刻開始，播放中持續把影片進度拉回時間軸（偏差大就跳、小就微調播放速度）

馬達本身的反應時間已經算進腳本（`DanceScriptBuilder` 會提早送指令）。實機看起來還是慢半拍時，
先用 `measure_latency.py` 量「開始動」的時間，再用 `--video-offset-ms` 把影片往後挪。

收到的腳本會存成 `dance_script.json`，之後按「播放腳本」也能重播。
遠端**沒有密碼**，同一個區網的人都能讓機器人動；不用時按「關閉 Wi-Fi 遠端」。

Kebbi 端 API（`ScriptServer`，HTTP 8765，全部回 JSON）：

| 方法 | 路徑 | 說明 |
|---|---|---|
| GET | `/status` | `playing`、`kebbiMs`、`timelineZeroMs`、`positionMs`（播放到影片第幾毫秒） |
| GET | `/time` | `kebbiMs`：Kebbi 時鐘（開機後單調毫秒），對時用 |
| POST | `/script[?play=1][&at=MS]` | 上傳腳本；`at`＝影片 t=0 對應的 Kebbi 時鐘 |
| POST | `/play[?at=MS]` | 播放已載入的腳本；指定 `at` 卻無法照時間開始時回 409 |
| POST | `/stop`、`/home` | 停止、歸位 |
| POST | `/motor-test?motor=&deg=&speed=` | 轉一顆馬達，機器人端每 10ms 讀角度，回傳開始動 / 到位時間 |
| GET | `/motions` | 內建 motion 清單 |
| POST | `/motion?name=` | 播一個內建 motion，每 20ms 取樣 10 顆馬達角度，播完回傳 `samples [[ms, d1..d10]]` |
| GET | `/trace[?since=MS]` | `/play`、`/script` 加 `trace=1` 時記錄的馬達角度 `samples [[kebbiMs, d1..d10]]` |

`/motor-test` 和 `/motion` 一次只跑一個（同時再送回 409）；`/stop` 隨時都能進來，會把馬達停在當下角度、中斷量測。

**沒有機器人時測試**：`FakeKebbi` 跑的是和 App 完全相同的接收器與播放器，只是把馬達指令印出來：

```bash
.venv/Scripts/python make_dance.py <影片> --skip-extract    # 會順便編譯 FakeKebbi
java -cp build/classes com.example.myapplication.pc.FakeKebbi
python kebbi_link.py send 127.0.0.1 out/<影片檔名>/dance_script.json --play
```

## 播放器行為（`DanceScriptPlayer`）

- 先送第一步，等 1.5 秒讓機器人就位，才開始計時
- 每一步都對齊絕對時間送出，不會越播越慢；落後時立刻補送
- 送出前再夾一次角度（`RobotMapper.maxDegFor`）與速度（≤150°/s），RobotMapper 不會驅動的馬達一律拒送
- 換臉事件和馬達步驟用同一個時間軸（同一時間先換臉）；第一次換臉時把 Kebbi 的臉叫到最上層，結束時收起來
- 正常播完自動歸位；按 Stop 則停在原地
