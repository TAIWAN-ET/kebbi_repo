# Kebbi 獨立版

整套流程都在 Kebbi Air S 的 CPU 上執行，不需要電腦，也不需要網路：看影片學舞、模仿鏡頭前的人、聽音樂編舞。

**目前狀態：** 程式、動作庫與模擬驗證完成，**還沒有在真的 Kebbi 上跑過**。實機要確認的項目列在 [docs/on-robot.md](docs/on-robot.md)。

| 文件 | 內容 |
|---|---|
| [docs/design.md](docs/design.md) | 流程、每一步怎麼做、為什麼這樣設計、和規格書 v0.8 的對照 |
| [docs/motion-library.md](docs/motion-library.md) | 動作庫格式、如何新增舞步 |
| [docs/motion-library-contents.md](docs/motion-library-contents.md) | 29 支舞步與限位一覽（自動產生），圖在 [docs/moves.png](docs/moves.png) |
| [docs/simulation.md](docs/simulation.md) | MuJoCo 驗證方法、結果與限制 |
| [docs/move-recognition.md](docs/move-recognition.md) | 舞步辨識：為什麼舊版認不出來、子序列 DTW、分數表、門檻與待真人影片確認的數字 |
| [docs/on-robot.md](docs/on-robot.md) | 安裝、操作、第一次上機的檢查順序 |
| [docs/testing.md](docs/testing.md) | 從電腦測試鏡頭分析與表情辨識；女媧 SDK 能做什麼、不能做什麼 |

## 資料夾

```
solo/
  core/      純 Java 核心，不依賴 Android；APK 和電腦上的模擬用同一份程式
  app/       Android App（com.taiwanet.kebbisolo），可和電腦連線版同時安裝
  library/   舞步定義、產生動作庫的程式；dist/ 是打包進 APK 的成品
  sim/       用 MuJoCo 重播演出、檢查碰撞
  tools/     電腦上用的影片分析與命令列工具
  testing/   從電腦測試 Kebbi 的工具：送照片或影片進去，收結果、算準確率與延遲、產生報告
```

## 編譯

```bash
./gradlew :solo-core:test            # 核心的單元測試
./gradlew :solo-app:assembleDebug    # solo/app/build/outputs/apk/debug/solo-app-debug.apk
```

推上 master 時 GitHub Actions 會自動編譯，放到 `kebbi-latest` 這個 release，檔名 `kebbi-solo.apk`（電腦連線版是 `kebbi.apk`）。
推上 `claude/project-thread-*` 或 `claude/build-apk-*` 分支時，放到該分支自己的 release `kebbi-br-<分支名去掉 claude/>`，例如 `claude/project-thread-k5igva` → `kebbi-br-project-thread-k5igva`。每個 release 都附 `build-info.txt`，寫明是哪個 commit 編的。開到 master 的 pull request 只編譯與測試，不發佈。

## 不接機器人，先在電腦上看結果

```bash
pip install mujoco numpy opencv-python imageio imageio-ffmpeg mediapipe

# 1. 影片 → 關鍵點與表情（和 APK 相同的模型）
python solo/tools/extract_pose.py 影片.mp4 pose.json --face solo/app/src/main/assets/face_landmarker.task
# 2. 關鍵點 → 馬達時間軸（和 APK 相同的程式）
./gradlew -q :solo-core:cli --args="plan solo/library/dist/kebbi_motion_library.json pose.json dance.json"
# 3. MuJoCo 重播，左邊原影片、右邊 Kebbi
python solo/sim/play_timeline.py dance.json --source 影片.mp4 --video out.mp4
```

第 2 步的 `plan` 可換成 `music`（WAV 編舞）、`showcase`（舞步展示）、`live`（模擬互動模式），參數見 [SoloCli.java](tools/cli/com/taiwanet/kebbi/solo/cli/SoloCli.java)。
