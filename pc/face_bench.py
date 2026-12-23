"""用公開表情資料集量表情辨識準確率：blendshape 規則（FaceRules）對照 PC 版的 FER+ 模型。

兩套資料都不用申請、授權允許研究使用，影片和抽出的影格都不要放進 repo：

- CREMA-D（91 位演員，Open Database License）：只有 neutral / happy / angry / sad 四類。
  git clone https://gitlab.com/cs-cooper-lab/crema-d-mirror.git（影片在 Git LFS，見 docs/face/accuracy.md）
  只取「只看影片」的群眾投票多數和演員要演的表情一致的片段，標註比較可靠。
- RAVDESS（24 位演員，CC BY-NC-SA 4.0）：五類都有（calm、fearful、disgust 不用）。
  https://zenodo.org/records/1188976 的 Video_Speech_Actor_XX.zip，只用無聲的 02- 開頭影片。

步驟：

    python face_bench.py extract crema   /data/crema   --out out/face_bench/crema.csv
    python face_bench.py extract ravdess /data/ravdess --out out/face_bench/ravdess.csv
    python face_bench.py report out/face_bench/crema.csv out/face_bench/ravdess.csv --md out/face_bench/report.md

extract：每段影片抽固定位置的影格，各跑一次 MediaPipe Face Landmarker（blendshape）和
PC 版 face_id 的 YuNet → SFace 對齊 → FER+，輸出一張圖一行的 CSV（只有數字，沒有影像）。
report：用 javac 編譯 solo/core 的 FaceRules.java 算 blendshape 規則的判斷（和機上同一份程式），
再算 balanced accuracy、macro-F1、混淆矩陣，信賴區間用「整位演員重抽」的 bootstrap。
"""

from __future__ import annotations

import argparse
import csv
import random
import subprocess
import sys
import zipfile
from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

PC_DIR = Path(__file__).resolve().parent
REPO = PC_DIR.parent
FACE_RULES = REPO / "solo" / "core" / "src" / "main" / "java" / "com" / "taiwanet" / "kebbi" / "solo" / "FaceRules.java"
NAMES = ["neutral", "happy", "surprised", "angry", "sad"]       # 同 FaceRules.NAMES
# FER+ 輸出順序（ONNX model zoo）。只取這五類的 logit 比大小；厭惡、害怕、輕蔑不在 Kebbi 的五張臉裡
FERPLUS_RAW = ["neutral", "happiness", "surprise", "sadness", "anger", "disgust", "fear", "contempt"]
FERPLUS_TO_5 = {"neutral": "neutral", "happiness": "happy", "surprise": "surprised",
                "sadness": "sad", "anger": "angry"}

CREMA_EMO = {"NEU": ("neutral", "N"), "HAP": ("happy", "H"), "ANG": ("angry", "A"), "SAD": ("sad", "S")}
RAVDESS_EMO = {"01": "neutral", "03": "happy", "04": "sad", "05": "angry", "08": "surprised"}
# 每段影片抽影格的位置（影片長度的比例）：避開開頭還沒做表情、結尾已經收回的部分
CREMA_AT = (0.5,)
RAVDESS_AT = (0.45, 0.65)


# --------------------------------------------------------------------------- 資料集清單
def crema_items(root: Path) -> list[dict]:
    items = []
    with open(root / "processedResults" / "summaryTable.csv", newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            name = row["FileName"]
            actor, _, emo, _ = name.split("_")
            if emo not in CREMA_EMO or row["FaceVote"] != CREMA_EMO[emo][1]:
                continue
            video = root / "VideoFlash" / f"{name}.flv"
            if video.stat().st_size < 10_000:       # 還是 Git LFS 的指標檔，影片沒下載
                continue
            items.append({"dataset": "crema", "actor": actor, "clip": name, "label": CREMA_EMO[emo][0],
                          "video": str(video), "at": CREMA_AT})
    return items


def ravdess_items(root: Path, cache: Path) -> list[dict]:
    """root 底下放 Video_Speech_Actor_XX.zip（或已解壓的 Actor_XX 資料夾）。"""
    items = []
    cache.mkdir(parents=True, exist_ok=True)
    for z in sorted(root.glob("Video_Speech_Actor_*.zip")):
        with zipfile.ZipFile(z) as zf:
            for info in zf.infolist():
                name = Path(info.filename).name
                parts = name[:-4].split("-")
                if not name.endswith(".mp4") or len(parts) != 7 or parts[0] != "02" or parts[2] not in RAVDESS_EMO:
                    continue
                out = cache / name
                if not out.exists():
                    out.write_bytes(zf.read(info))
                items.append({"dataset": "ravdess", "actor": parts[6], "clip": name[:-4],
                              "label": RAVDESS_EMO[parts[2]], "video": str(out), "at": RAVDESS_AT})
    for video in sorted(root.glob("Actor_*/02-*.mp4")):
        parts = video.stem.split("-")
        if parts[2] in RAVDESS_EMO:
            items.append({"dataset": "ravdess", "actor": parts[6], "clip": video.stem,
                          "label": RAVDESS_EMO[parts[2]], "video": str(video), "at": RAVDESS_AT})
    return items


# --------------------------------------------------------------------------- 抽影格 + 兩種方法
_worker = {}


def _init_worker(face_model: str, models_dir: str, scale: float = 1.0) -> None:
    from mediapipe.tasks import python as mp_python
    from mediapipe.tasks.python import vision
    sys.path.insert(0, str(PC_DIR / "face_id"))
    from core.face import FaceEngine
    from core.models import MODELS

    options = vision.FaceLandmarkerOptions(
        base_options=mp_python.BaseOptions(model_asset_path=face_model),
        running_mode=vision.RunningMode.IMAGE, num_faces=1,
        min_face_detection_confidence=0.3, output_face_blendshapes=True)
    _worker["mp"] = vision.FaceLandmarker.create_from_options(options)
    models = {k: Path(models_dir) / m["file"] for k, m in MODELS.items()}
    _worker["fer"] = FaceEngine(models, log=lambda *_: None)     # 和 PC 版 v0_face 相同的預設門檻
    _worker["scale"] = scale


def _frames(video: str, at: tuple[float, ...]):
    import cv2
    cap = cv2.VideoCapture(video)
    frames = []
    for i in range(int(cap.get(cv2.CAP_PROP_FRAME_COUNT))):
        ok, bgr = cap.read()
        if not ok:
            break
        frames.append(bgr)
    cap.release()
    return [(a, frames[min(len(frames) - 1, int(a * len(frames)))]) for a in at] if frames else []


def _analyze(item: dict) -> list[dict]:
    import cv2
    import mediapipe as mp
    import numpy as np
    from extract_face import HEAD_MIN_SIZE_PX

    rows = []
    for at, bgr in _frames(item["video"], item["at"]):
        row = {k: item[k] for k in ("dataset", "actor", "clip", "label")}
        row["at"] = at
        scale = _worker["scale"]
        if scale < 1.0:
            # 模擬站得比較遠：縮小再放大回原尺寸，臉的細節變少但大小不變（兩種方法看到同一張）
            h, w = bgr.shape[:2]
            small = cv2.resize(bgr, (max(1, int(w * scale)), max(1, int(h * scale))), interpolation=cv2.INTER_AREA)
            bgr = cv2.resize(small, (w, h), interpolation=cv2.INTER_CUBIC)
        img = bgr
        side = max(img.shape[:2])
        if side < HEAD_MIN_SIZE_PX:                 # 和 eval_face.py 相同：小圖先放大
            f = HEAD_MIN_SIZE_PX / side
            img = cv2.resize(img, None, fx=f, fy=f, interpolation=cv2.INTER_CUBIC)
        rgb = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
        r = _worker["mp"].detect(mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb))
        row["mp_detected"] = int(bool(r.face_blendshapes))
        if r.face_blendshapes:
            for c in r.face_blendshapes[0]:
                row[c.category_name] = f"{c.score:.4f}"

        eng = _worker["fer"]
        faces = eng._detect(bgr)
        row["fer_detected"] = int(bool(faces))
        if faces:
            aligned = eng.recognizer.alignCrop(bgr, faces[0])
            gray = cv2.resize(cv2.cvtColor(aligned, cv2.COLOR_BGR2GRAY), (64, 64)).astype(np.float32)
            logits = eng.emotion_sess.run(None, {eng.emotion_input: gray.reshape(1, 1, 64, 64)})[0].ravel()
            for name, v in zip(FERPLUS_RAW, logits):
                row[f"fer_{name}"] = f"{float(v):.4f}"
        rows.append(row)
    return rows


def cmd_extract(args) -> int:
    if args.dataset == "crema":
        items = crema_items(args.root)
    else:
        items = ravdess_items(args.root, args.cache or args.root / "_frames_cache")
    if args.limit:
        items = items[:args.limit]
    print(f"{args.dataset}: {len(items)} clips, {len({i['actor'] for i in items})} actors", flush=True)
    face_model = str(args.face_model)
    rows: list[dict] = []
    with ProcessPoolExecutor(args.jobs, initializer=_init_worker,
                             initargs=(face_model, str(args.models_dir), args.scale)) as pool:
        for n, r in enumerate(pool.map(_analyze, items, chunksize=8), 1):
            rows += r
            if n % 200 == 0:
                print(f"  {n}/{len(items)}", flush=True)
    keys: list[str] = []
    for r in rows:
        keys += [k for k in r if k not in keys]
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with open(args.out, "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, keys, lineterminator="\n")
        w.writeheader()
        w.writerows(rows)
    print(f"wrote {args.out} ({len(rows)} images)")
    return 0


# --------------------------------------------------------------------------- 評分
def rules_predict(rows: list[dict], build: Path) -> list[str]:
    """用 javac 編 FaceRules.java，逐行餵 blendshape，回傳表情名稱（沒偵測到臉是 none）。"""
    sys.path.insert(0, str(PC_DIR))
    from make_dance import find_jdk_tool
    build.mkdir(parents=True, exist_ok=True)
    subprocess.run([find_jdk_tool("javac"), "--release", "8", "-encoding", "UTF-8", "-nowarn",
                    "-d", str(build), str(FACE_RULES)], check=True)
    keys = sorted({k for r in rows for k in r if k[:1].islower() and not k.startswith(("fer_", "mp_"))
                   and k not in ("dataset", "actor", "clip", "label", "at")})
    text = ",".join(keys) + "\n" + "\n".join(",".join(r.get(k, "") for k in keys) for r in rows) + "\n"
    out = subprocess.run([find_jdk_tool("java"), "-cp", str(build), "com.taiwanet.kebbi.solo.FaceRules"],
                         input=text, capture_output=True, text=True, encoding="utf-8", check=True).stdout
    return [line.split(",")[0] for line in out.splitlines()]


def fer_predict(row: dict) -> str:
    if row.get("fer_detected") != "1":
        return "none"
    best = max(FERPLUS_TO_5, key=lambda k: float(row[f"fer_{k}"]))
    return FERPLUS_TO_5[best]


def metrics(labels: list[str], preds: list[str]) -> dict:
    """沒偵測到臉（none）當成判成 neutral：機器人看不到臉時就是維持預設臉。"""
    preds = ["neutral" if p == "none" else p for p in preds]
    classes = [c for c in NAMES if c in labels]
    cm = {t: {p: 0 for p in NAMES} for t in NAMES}
    for t, p in zip(labels, preds):
        cm[t][p] += 1
    recall = {c: cm[c][c] / max(1, sum(cm[c].values())) for c in classes}
    f1 = {}
    for c in classes:
        tp = cm[c][c]
        prec = tp / max(1, sum(cm[t][c] for t in NAMES))
        f1[c] = 0.0 if tp == 0 else 2 * prec * recall[c] / (prec + recall[c])
    return {"n": len(labels), "acc": sum(t == p for t, p in zip(labels, preds)) / max(1, len(labels)),
            "bacc": sum(recall.values()) / len(classes), "f1": sum(f1.values()) / len(classes),
            "recall": recall, "per_f1": f1, "cm": cm, "classes": classes}


def bootstrap(rows: list[dict], preds: list[str], key: str, reps: int = 1000, seed: int = 1) -> tuple[float, float]:
    """以演員為單位重抽，算 key（bacc / f1）的 95% 區間；同一位演員的照片彼此相關，不能逐張重抽。"""
    by_actor = defaultdict(list)
    for i, r in enumerate(rows):
        by_actor[r["actor"]].append(i)
    actors = sorted(by_actor)
    rng = random.Random(seed)
    vals = []
    for _ in range(reps):
        idx = [i for a in (rng.choice(actors) for _ in actors) for i in by_actor[a]]
        vals.append(metrics([rows[i]["label"] for i in idx], [preds[i] for i in idx])[key])
    vals.sort()
    return vals[int(0.025 * reps)], vals[int(0.975 * reps) - 1]


def cm_table(m: dict) -> list[str]:
    head = "| 標註 \\ 判成 | " + " | ".join(NAMES) + " | 召回率 |"
    lines = [head, "|" + "---|" * (len(NAMES) + 2)]
    for t in m["classes"]:
        lines.append(f"| {t} | " + " | ".join(str(m["cm"][t][p]) for p in NAMES) + f" | {m['recall'][t]:.2f} |")
    return lines


def cmd_report(args) -> int:
    md = ["# 表情辨識準確率（公開資料集）", "",
          "FaceRules 的權重是用 CREMA-D 和 RAVDESS 全部演員訓練的，所以它在這兩套資料上的分數是訓練集成績，"
          "會偏高；保留測試集（沒看過的演員）的成績用 face_fit.py 量。FER+ 沒用這兩套資料訓練過。", ""]
    for path in args.csv:
        with open(path, newline="", encoding="utf-8") as f:
            rows = list(csv.DictReader(f))
        labels = [r["label"] for r in rows]
        methods = {"blendshape 線性模型（FaceRules）": rules_predict(rows, PC_DIR / "build" / "face_rules"),
                   "FER+（PC 版 face_id）": [fer_predict(r) for r in rows]}
        name = rows[0]["dataset"]
        md += [f"## {name}", "",
               f"{len(rows)} 張、{len({r['actor'] for r in rows})} 位演員、{len({r['clip'] for r in rows})} 段影片。"
               f"MediaPipe 找到臉 {sum(r['mp_detected'] == '1' for r in rows)} 張，"
               f"YuNet 找到臉 {sum(r['fer_detected'] == '1' for r in rows)} 張；找不到臉算判成 neutral。", "",
               "| 方法 | balanced accuracy（95% 區間） | macro-F1（95% 區間） | 整體正確率 |", "|---|---|---|---|"]
        results = {}
        for label, preds in methods.items():
            m = metrics(labels, preds)
            b_lo, b_hi = bootstrap(rows, preds, "bacc")
            f_lo, f_hi = bootstrap(rows, preds, "f1")
            md.append(f"| {label} | {m['bacc']:.3f}（{b_lo:.3f}–{b_hi:.3f}） | {m['f1']:.3f}（{f_lo:.3f}–{f_hi:.3f}） "
                      f"| {m['acc']:.3f} |")
            results[label] = m
        md.append(f"\n只算這套資料有的類別（{', '.join(results[next(iter(results))]['classes'])}），"
                  f"隨機猜的 balanced accuracy 是 {1 / len(results[next(iter(results))]['classes']):.2f}。\n")
        for label, m in results.items():
            md += [f"### {name}：{label}", ""] + cm_table(m) + [""]
    text = "\n".join(md)
    print(text)
    if args.md:
        args.md.parent.mkdir(parents=True, exist_ok=True)
        args.md.write_text(text, encoding="utf-8")
    return 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Expression accuracy on public datasets")
    sub = p.add_subparsers(dest="cmd", required=True)
    e = sub.add_parser("extract")
    e.add_argument("dataset", choices=["crema", "ravdess"])
    e.add_argument("root", type=Path)
    e.add_argument("--out", type=Path, required=True)
    e.add_argument("--cache", type=Path, default=None, help="RAVDESS: where to unzip the videos")
    e.add_argument("--face-model", type=Path, default=PC_DIR / "models" / "face_landmarker.task")
    e.add_argument("--models-dir", type=Path, default=PC_DIR / "models", help="yunet / sface / ferplus .onnx")
    e.add_argument("--jobs", type=int, default=4)
    e.add_argument("--limit", type=int, default=0)
    e.add_argument("--scale", type=float, default=1.0,
                   help="shrink each frame by this factor and scale it back (simulates a face further away)")
    r = sub.add_parser("report")
    r.add_argument("csv", type=Path, nargs="+")
    r.add_argument("--md", type=Path, default=None)
    args = p.parse_args(argv)
    return cmd_extract(args) if args.cmd == "extract" else cmd_report(args)


if __name__ == "__main__":
    sys.exit(main())
