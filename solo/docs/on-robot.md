# 安裝與第一次上機

## 安裝

```bash
adb install -r kebbi-solo.apk
adb shell am start -n com.taiwanet.kebbisolo/com.taiwanet.kebbi.solo.app.MainActivity
```

第一次開啟 App 後會建立媒體資料夾，把影片與音樂放進去：

```bash
adb push dance.mp4 /sdcard/Android/data/com.taiwanet.kebbisolo/files/media/
```

### 建議加裝 MoveNet（約快一倍）

模型檔沒有放進 repo。從 Google 的 MoveNet 頁面下載 `singlepose/lightning` 的 TFLite **int8** 版，改名後放進 App 資料夾，不用重新編譯：

```bash
curl -L -o movenet_lightning_int8.tflite "https://tfhub.dev/google/lite-model/movenet/singlepose/lightning/tflite/int8/4?lite-format=tflite"
adb push movenet_lightning_int8.tflite /sdcard/Android/data/com.taiwanet.kebbisolo/files/
```

（這個網址沒有在開發環境測過；失效的話到 Kaggle Models 搜尋 MoveNet。）
分析影片時畫面會顯示用的是哪個模型。

App 本身不連網路，沒有 Wi-Fi 也能用；MediaPipe 套件內含 Google 的使用統計回報，連上網路時可能會送出。

## 操作

| 按鈕 | 作用 |
|---|---|
| 停止 | 馬達停在現在的角度 |
| 跟影片跳舞 | 選影片，分析後與影片同步演出；同一支影片第二次不用重算 |
| 模仿鏡頭前的人 | 互動模式，像照鏡子 |
| 聽音樂編舞 | 選音樂，找節拍後自動編舞；每次編的都不同 |
| 舞步展示 | 依序跳完 29 支舞步，約 2 分鐘 |
| 回休息姿勢 | 慢慢放下手 |
| 效能量測 | 量各步驟耗時，機器人不會動 |
| 鏡頭與表情測試 | 顯示鏡頭畫面、骨架與五種表情分數，最長 5 分鐘，機器人不會動 |
| 女媧相機測試 | 用女媧 Camera SDK 跑 20 秒，看它回傳什麼 |
| 底盤測試 | 左右轉、前後走 10 cm，用陀螺儀量轉向方向與延遲，見 [base.md](base.md) |

設定：左右鏡像、使用動作庫舞步、顯示 Kebbi 的臉（會蓋住影片畫面）、底盤移動（預設關閉）與範圍、播放速度、動作提早多少、相機旋轉。

也可以從電腦啟動：

```bash
adb shell am start -n com.taiwanet.kebbisolo/com.taiwanet.kebbi.solo.app.MainActivity --es mode dance --es file dance.mp4
# mode：dance、music（都要 file）、live、show、bench、basetest、stop；test 由測試工具使用，見 testing.md
```

## 第一次上機的順序

前後左右各留 50 公分，手放在停止鈕旁。先關掉電腦連線版，避免兩個 App 同時指揮馬達。

1. **電腦端測試**。先跑 [testing.md](testing.md) 的「第一次建議的順序」，確認鏡頭、模型與臉部動畫都正常。機器人不會動。
2. **回休息姿勢**。確認有連到馬達、方向正確。
3. **舞步展示**。全程看著，有任何擦撞就按停止，記下大約第幾秒，對照 `last_timeline.json` 就知道是哪一支。
4. **跟影片跳舞**，先用 `05_studio_man_10s.mp4`。關掉「顯示 Kebbi 的臉」，才能同時看到影片與動作。
   動作整體偏慢就調大「動作提早」，偏快就調小。
5. 打開臉再跳一次，看表情有沒有換。
6. **模仿鏡頭前的人**。顯示沒看到人時，先試「相機轉幾度」。

## 把結果抓回電腦

```bash
adb pull /sdcard/Android/data/com.taiwanet.kebbisolo/files/reports/
adb pull /sdcard/Android/data/com.taiwanet.kebbisolo/files/poses/
```

- `reports/report_*.json`：每次演出的分析耗時、指令晚了多少、`ctlMotor` 耗時。
- `reports/last_timeline.json`：最後一次演出，可以直接給 `play_timeline.py` 重播。
- `poses/*.json`：影片分析結果，可以給 `SoloCli plan` 重新規劃。

## 還沒確認、要靠實機回答的

| 項目 | 目前用的值 |
|---|---|
| 臉部動畫名稱是否正確、換臉要提早多少 | 沿用舊程式的名稱，用 `kebbi_test.py faces` 確認；200 ms |
| Kebbi 的臉顯示時，影片聲音與相機是否正常 | 用前景服務讓 App 退到背景時仍能工作，還沒確認 |
| 女媧相機服務和自己開鏡頭能否並存 | 官方文件沒寫，用 `kebbi_test.py nuwa --together` 確認 |
| 影片聲音的實際延遲 | 由播放器回報，再用「動作提早」微調 |
| 相機安裝角度 | 依系統回報，可手動轉 |
| 分析一支影片實際多久、記憶體是否足夠 | 未知 |
| 底盤的轉向正負號、反應延遲、加速度、App 被強制關閉時會不會停 | 估計值，先跑「底盤測試」，順序見 [base.md](base.md#上機順序) |
