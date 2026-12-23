# 表情辨識準確率（公開資料集）

2026-12-23 第一次用「沒參與調參的人」量表情辨識。結論：

- 原本手調門檻的 blendshape 規則，在保留測試集上 5 類 balanced accuracy 只有 **0.36**，沒達到規格 v0.9 NFR-8 暫定的 0.40。
  規格 v0.8 寫的 47% 是在調門檻的同一批照片上量的，偏高。
- PC 版的 FER+ 模型是 **0.44**，比舊規則好，但幾乎認不出生氣和難過。
- 換成用公開資料訓練的線性模型（還是吃 MediaPipe 的 blendshape，機上多算 5×51 次乘加）後是 **0.52**（95% 區間 0.49–0.54），
  macro-F1 0.51，五類都比舊規則好或持平。這版已經寫進 `FaceRules.java`，獨立版和電腦連線版共用。

| 方法 | 5 類 balanced accuracy（95% 區間） | macro-F1（95% 區間） | 平常 | 開心 | 驚訝 | 生氣 | 難過 |
|---|---|---|---|---|---|---|---|
| 舊 blendshape 規則（v0.8） | 0.362（0.336–0.389） | 0.317（0.295–0.337） | 0.67 | 0.73 | 0.23 | 0.17 | 0.01 |
| FER+（PC 版 face_id） | 0.444（0.418–0.471） | 0.411（0.380–0.439） | 0.93 | 0.70 | 0.28 | 0.15 | 0.16 |
| **線性 blendshape 模型（新）** | **0.516（0.493–0.539）** | **0.512（0.489–0.534）** | 0.62 | 0.72 | 0.29 | 0.45 | 0.50 |

後面五欄是各類的召回率（標成這類的照片有多少被認對）。隨機猜的 balanced accuracy 是 0.20。
表是兩套資料合起來（5,197 張、115 位演員）的成績；線性模型的每張照片都是用「沒看過這位演員」的模型判的。
區間是以演員為單位重抽 1000 次的 bootstrap。

## 資料

兩套都不用申請、授權允許非商用研究使用。影片、影格都沒有放進 repo，repo 裡只有程式和由資料算出的模型權重。

| 資料集 | 授權 | 取得方式 | 用到的部分 | 張數 |
|---|---|---|---|---|
| [CREMA-D](https://github.com/CheyneyComputerScience/CREMA-D) | Open Database License（內容 DbCL） | GitLab 鏡像 `git clone https://gitlab.com/cs-cooper-lab/crema-d-mirror.git`，影片用 `git lfs pull --include=...` 下載 | 平常、開心、生氣、難過四類，91 位演員；只取「只看影片」的群眾投票多數和演員要演的表情一致的 3,469 段 | 每段中間一格，3,469 張 |
| [RAVDESS](https://zenodo.org/records/1188976) | CC BY-NC-SA 4.0 | Zenodo 的 `Video_Speech_Actor_01..24.zip` | 無聲版（02- 開頭）的平常、開心、難過、生氣、驚訝，24 位演員、864 段 | 每段 45%、65% 兩格，1,728 張 |

CREMA-D 的 README 請使用者填一份登記表（不是申請，不填也能下載）；正式報告引用時兩套都要依授權標示出處。
CREMA-D 沒有驚訝，所以 5 類的數字主要看 RAVDESS 和合併結果。

## 各資料集的成績

線性模型：A 半演員訓練、B 半測試再對調（依演員編號奇偶分），另一套資料整套加進訓練。
「跨資料集」是完全只用另一套資料訓練，看換場景會掉多少。

| 測試資料 | 舊規則 | FER+ | 線性模型（同資料另一半演員 + 另一套） | 線性模型（只用另一套） |
|---|---|---|---|---|
| CREMA-D（4 類） | 0.372 | 0.455 | **0.556**（0.530–0.582） | 0.495 |
| RAVDESS（5 類） | 0.419 | 0.486 | **0.524**（0.480–0.570） | 0.504 |
| CREMA-D，畫面縮成 0.3 倍再放大（臉約 45 px，模擬站遠） | 0.350 | 0.445 | **0.529**（0.503–0.554） | |

線性模型（合併、保留演員）的混淆矩陣：

| 標註 \ 判成 | neutral | happy | surprised | angry | sad | 召回率 |
|---|---|---|---|---|---|---|
| neutral | 740 | 55 | 73 | 124 | 198 | 0.62 |
| happy | 162 | 1149 | 87 | 95 | 107 | 0.72 |
| surprised | 84 | 29 | 112 | 102 | 57 | 0.29 |
| angry | 289 | 133 | 160 | 543 | 90 | 0.45 |
| sad | 209 | 81 | 70 | 44 | 404 | 0.50 |

## 要注意的地方

- **平常臉比較容易被誤判成別的表情**：平常的召回率從 0.67 降到 0.62，主要是被判成難過（198 張）和生氣（124 張）。
  機器人上這代表多換臉；換臉還要通過 500 ms 穩定和 1200 ms 停留，單張誤判不一定會換。
  如果實機看起來太常亂換，把 `FaceRules.MIN_SCORE` 從 0.35 調高：0.5 時平常臉的召回率升到約 0.8，但 balanced accuracy 掉到 CREMA-D 0.52、RAVDESS 0.44。
- **驚訝仍然弱**（召回率 0.29，常和生氣混淆），三種方法都一樣；RAVDESS 的驚訝演得比較收斂，眉毛 blendshape 很小。
- 兩套都是演員在棚內正面拍、光線好，邊講話邊演。Kebbi 鏡頭的角度、距離、光線都還沒量；
  上機後用 `solo/testing/kebbi_test.py camera` 和 `screen` 再量一次，結果補在這裡。
- `C=0.1`、`MIN_SCORE=0.35` 是在 3×4 的小網格裡用同一組交叉驗證挑的，數字可能稍微樂觀（網格裡最好和最差相差約 0.03）。
- FER+ 只取 5 類的 logit 比大小（厭惡、害怕、輕蔑不在 Kebbi 的五張臉裡）；找不到臉兩種方法都算判成平常，這次兩邊各只漏 1 張。

## 怎麼重跑

需要 `pc/requirements.txt` 的套件、`scikit-learn`、JDK，以及 `pc/models/` 裡的 `face_landmarker.task` 和 face_id 的三個 ONNX 檔（第一次跑 PC 版會自動下載）。

```bash
cd pc
python face_bench.py extract crema   /data/crema   --out out/face_bench/crema.csv
python face_bench.py extract ravdess /data/ravdess --out out/face_bench/ravdess.csv
python face_fit.py out/face_bench/crema.csv out/face_bench/ravdess.csv          # 保留測試集成績（上面的表）
python face_bench.py report out/face_bench/crema.csv out/face_bench/ravdess.csv # 目前 FaceRules 對 FER+（訓練集成績，只用來對照）
python face_fit.py out/face_bench/crema.csv out/face_bench/ravdess.csv --write-java   # 用全部資料重訓並寫進 FaceRules.java
```

`extract --scale 0.3` 會把每張影格縮小再放大，模擬臉比較小。
加入新資料（例如之後自己拍的 Kebbi 鏡頭照片）時，照同樣的 CSV 欄位輸出，再一起丟給 `face_fit.py`。
自己拍的照片要以「人」分開訓練和測試，同一個人不能兩邊都有。
