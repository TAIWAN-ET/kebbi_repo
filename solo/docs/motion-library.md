# 動作庫

成品是 `solo/library/dist/kebbi_motion_library.json`，由 `build_library.py` 產生，APK 直接讀這一份。

## 內容

| 欄位 | 說明 |
|---|---|
| `motors` | 10 顆馬達的安全範圍、起動延遲、指令轉速對實際轉速的對照、最後的趨近時間常數（`fit_motors.py` 由實測擬合） |
| `kinematics` | 手臂各軸位置與方向、碰撞用膠囊體（來自 `pc/report/kebbi.glb`） |
| `sdf` | 身體的距離場，用來快速判斷手臂離身體多遠 |
| `faces` | 五種表情對應的 Kebbi 臉部動畫名稱 |
| `armPoses` | 1026 個手臂姿勢：四顆馬達角度，以及正面看過去上臂、前臂的方向。左右手共用 |
| `moves` | 29 支舞步 |

## 一支舞步

| 欄位 | 說明 |
|---|---|
| `id`、`zh`、`category` | 識別、中文名稱、類別 |
| `energy` | 1 到 3，音樂編舞依音量挑選 |
| `beats`、`loop` | 長度（拍）、能否循環 |
| `maxBpm` | 馬達實際轉得過去的最快速度 |
| `face` | 搭配的表情，可空 |
| `keys` | 關鍵姿勢：第幾拍、10 顆馬達角度 |

動作以「拍」而不是秒定義，所以同一支舞步能配合任何速度的音樂。

## 馬達編號

1 頭上下、2 頭左右、3 到 6 右手（肩 Z、肩 Y、肩 X、肘）、7 到 10 左手（同順序）。左右是 Kebbi 自己的左右。

可用範圍由實測限位與模型中不會碰撞的範圍一起決定，確切數字見[內容一覽](motion-library-contents.md)。

## 新增舞步

1. 在 `solo/library/moves.py` 仿照現有寫法加一支，只要寫關鍵姿勢；標成可鏡像的會自動產生另一邊。
2. 執行 `MUJOCO_GL=osmesa python solo/library/build_library.py`（Windows 不用設 `MUJOCO_GL`）。它會檢查每支舞步整段路徑的碰撞與最快速度，不合格就停下來並指出是哪一支。
3. 執行 `./gradlew :solo-core:test`，再重新編譯 APK。

## 還沒確認的

- **臉部動畫名稱**（`TTS_JoyA` 等）沿用舊程式，Nuwa 文件沒有公布清單，名稱錯了 SDK 也不會報錯，要在機器人上看臉有沒有變。
- 舞步好不好看只在模擬中看過。
