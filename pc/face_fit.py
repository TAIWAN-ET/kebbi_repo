"""用 face_bench.py 抽出的 blendshape CSV 訓練線性表情模型，並用「依演員分兩半」量保留測試集準確率。

    python face_fit.py out/face_bench/crema.csv out/face_bench/ravdess.csv --md out/face_bench/fit.md
    python face_fit.py ... --write-java        # 用全部資料重訓，把權重寫進 FaceRules.java

做法：52 個 blendshape 標準化 → 多類別 logistic regression（5 類，類別權重平衡），標準化併進權重。
評估：每套資料把演員依編號分成兩半，A 半訓練、B 半測試，再對調，兩次的測試結果合起來算分數；
同一位演員不會同時出現在訓練和測試裡。也報「只用另一套資料訓練」的跨資料集成績，看換場景會掉多少。
判斷方式和機上相同：非 neutral 類別的機率最高且 ≥ MIN_SCORE 才算，否則 neutral（見 FaceRules.best）。
"""

from __future__ import annotations

import argparse
import csv
import re
import sys
import warnings
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from face_bench import FACE_RULES, NAMES, bootstrap, cm_table, metrics  # noqa: E402

META = ("dataset", "actor", "clip", "label", "at")


def load(paths: list[Path]) -> tuple[list[dict], list[str]]:
    rows: list[dict] = []
    for p in paths:
        with open(p, newline="", encoding="utf-8") as f:
            rows += list(csv.DictReader(f))
    keys = sorted({k for r in rows for k in r if k[:1].islower() and k not in META
                   and not k.startswith(("fer_", "mp_")) and k != "_neutral"})
    return rows, keys


def features(rows: list[dict], keys: list[str]) -> np.ndarray:
    return np.array([[float(r.get(k) or 0.0) for k in keys] for r in rows], dtype=np.float64)


class Linear:
    """先把每個 blendshape 標準化再做 logistic regression；標準化可以併進權重，機上仍是一個線性式。"""

    def __init__(self, x: np.ndarray, y: np.ndarray, c: float):
        from sklearn.linear_model import LogisticRegression
        warnings.filterwarnings("ignore", category=FutureWarning)     # 新版 sklearn 把 C 改名 alpha
        self.mean = x.mean(0)
        self.std = x.std(0) + 1e-3
        lr = LogisticRegression(C=c, class_weight="balanced", max_iter=5000).fit((x - self.mean) / self.std, y)
        self.weights = np.zeros((len(NAMES), x.shape[1]))
        self.bias = np.zeros(len(NAMES))
        self.weights[lr.classes_] = lr.coef_ / self.std
        self.bias[lr.classes_] = lr.intercept_ - (lr.coef_ * self.mean / self.std).sum(1)
        missing = [c for c in range(len(NAMES)) if c not in lr.classes_]
        self.bias[missing] = -1e3                               # 訓練資料沒有的類別永遠不選

    def proba(self, x: np.ndarray) -> np.ndarray:
        z = x @ self.weights.T + self.bias
        z = np.exp(z - z.max(1, keepdims=True))
        return z / z.sum(1, keepdims=True)


def fit(x: np.ndarray, y: np.ndarray, c: float) -> Linear:
    return Linear(x, y, c)


def predict(model, x: np.ndarray, min_score: float) -> list[str]:
    """機上的判斷方式：neutral 固定 0 分，其他類別機率最高且 ≥ min_score 才採用。"""
    p = model.proba(x)
    p[:, 0] = 0.0
    best = p.argmax(1)
    return [NAMES[b] if p[i, b] >= min_score else "neutral" for i, b in enumerate(best)]


def half(actor: str) -> int:
    return int(re.sub(r"\D", "", actor)) % 2


def java_block(model, keys: list[str]) -> str:
    """把權重寫成 Java 陣列；neutral 那一列也保留，機率要用全部五類算。"""
    w, b = model.weights, model.bias
    lines = ["    // <face_fit.py> 由 pc/face_fit.py --write-java 產生，不要手改", "    static final String[] KEYS = {"]
    for i in range(0, len(keys), 4):
        lines.append("            " + ", ".join(f'"{k}"' for k in keys[i:i + 4]) + ",")
    lines.append("    };")
    lines.append("    static final float[] BIAS = {" + ", ".join(f"{v:.4f}f" for v in b) + "};")
    lines.append("    static final float[][] WEIGHTS = {")
    for row, name in zip(w, NAMES):
        lines.append(f"            {{  // {name}")
        for i in range(0, len(row), 8):
            lines.append("                " + ", ".join(f"{v:.4f}f" for v in row[i:i + 8]) + ",")
        lines.append("            },")
    lines.append("    };")
    lines.append("    // </face_fit.py>")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Fit + cross-validate a linear blendshape expression model")
    p.add_argument("csv", type=Path, nargs="+")
    p.add_argument("--c", type=float, default=0.1, help="inverse regularization strength")
    p.add_argument("--min-score", type=float, default=0.35)
    p.add_argument("--md", type=Path, default=None)
    p.add_argument("--write-java", action="store_true")
    args = p.parse_args(argv)

    rows, keys = load(args.csv)
    x = features(rows, keys)
    y = np.array([NAMES.index(r["label"]) for r in rows])
    datasets = sorted({r["dataset"] for r in rows})
    md = [f"# 線性 blendshape 模型（C={args.c}、MIN_SCORE={args.min_score}）", "",
          "| 測試資料 | 訓練資料 | balanced accuracy（95% 區間） | macro-F1（95% 區間） |", "|---|---|---|---|"]
    tables = []
    for d in datasets:
        idx = [i for i, r in enumerate(rows) if r["dataset"] == d]
        sub = [rows[i] for i in idx]
        # 同資料集、依演員分兩半（另一套資料整套也加進訓練）
        preds = [""] * len(rows)
        for h in (0, 1):
            train = [i for i, r in enumerate(rows) if r["mp_detected"] == "1"
                     and (r["dataset"] != d or half(r["actor"]) != h)]
            test = [i for i in idx if half(rows[i]["actor"]) == h]
            model = fit(x[train], y[train], args.c)
            for i, pr in zip(test, predict(model, x[test], args.min_score)):
                preds[i] = pr if rows[i]["mp_detected"] == "1" else "none"
        sp = [preds[i] for i in idx]
        m = metrics([r["label"] for r in sub], sp)
        bl, bh = bootstrap(sub, sp, "bacc")
        fl, fh = bootstrap(sub, sp, "f1")
        md.append(f"| {d}（保留的一半演員） | 另一半演員 + 其他資料集 | {m['bacc']:.3f}（{bl:.3f}–{bh:.3f}） "
                  f"| {m['f1']:.3f}（{fl:.3f}–{fh:.3f}） |")
        tables += [f"### {d}：線性模型（演員分兩半）", ""] + cm_table(m) + [""]
        # 跨資料集：完全沒看過這套資料
        others = [i for i, r in enumerate(rows) if r["dataset"] != d and r["mp_detected"] == "1"]
        if others:
            model = fit(x[others], y[others], args.c)
            sp = [pr if rows[i]["mp_detected"] == "1" else "none"
                  for i, pr in zip(idx, predict(model, x[idx], args.min_score))]
            m = metrics([r["label"] for r in sub], sp)
            bl, bh = bootstrap(sub, sp, "bacc")
            fl, fh = bootstrap(sub, sp, "f1")
            md.append(f"| {d}（全部） | 只用其他資料集 | {m['bacc']:.3f}（{bl:.3f}–{bh:.3f}） "
                      f"| {m['f1']:.3f}（{fl:.3f}–{fh:.3f}） |")
    text = "\n".join(md + [""] + tables)
    print(text)
    if args.md:
        args.md.write_text(text, encoding="utf-8")

    if args.write_java:
        train = [i for i, r in enumerate(rows) if r["mp_detected"] == "1"]
        model = fit(x[train], y[train], args.c)
        src = FACE_RULES.read_text(encoding="utf-8")
        block = java_block(model, keys)
        src, n = re.subn(r"    // <face_fit\.py>.*?// </face_fit\.py>", lambda _: block, src, flags=re.S)
        if n != 1:
            sys.exit("FaceRules.java 裡找不到 // <face_fit.py> ... // </face_fit.py> 區塊")
        src = re.sub(r"(public static final float MIN_SCORE = )[0-9.]+f;", rf"\g<1>{args.min_score}f;", src)
        FACE_RULES.write_text(src, encoding="utf-8")
        print(f"wrote weights ({len(train)} faces, {len(keys)} blendshapes) to {FACE_RULES}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
