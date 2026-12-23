"""由實機量測資料擬合馬達模型，產生 data/motor_model.json（build_library.py 讀它）。

    python solo/library/fit_motors.py            # 擬合、交叉驗證、和舊模型比較，寫出 motor_model.json
    python solo/library/fit_motors.py --report   # 只印比較，不寫檔

資料：data/motor_bench_run1.json（pc/motor_bench.py 在實機上的量測，App 端每 ~35 ms 讀一次
getMotorPresentPositionInDegree）。

為什麼要重新擬合：
  角度讀值大約每 105 ms 才更新一次，中間讀到的都是同一個數字（樓梯狀）。舊的 motor_response.json
  和 bench_summary.md 都直接拿「行程 10% 到 80%（或 90%）之間花了多久」算平均轉速，但 10%、80%、90%
  落在哪一階是運氣，所以同一筆資料算出 M3@200 一份是 212.6°/s、一份是 110.2°/s，兩份都不對；
  「開始動」也一律晚了 0~105 ms，所以舊的起動延遲 143~208 ms 偏大。
  這裡改成只用「讀值剛變的那一刻」（感測器更新點，時間誤差 ±17 ms）去擬合整條曲線。

模型（每顆馬達；Java 的 MotorSim 與 solo/sim/play_timeline.py 用同一個）：
  指令送出 → 等 delayMs（靜止起動；轉動中再下指令用 movingDelayMs）→
  以 speed(指令速度) 等速轉向目標 → 離目標剩 speed × tauMs 以內時改成指數趨近（時間常數 tauMs）。
  「最後幾度慢慢靠上去」就是舊模型到位時間比實測早 100~220 ms 的原因。
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np
from scipy.optimize import least_squares

HERE = Path(__file__).resolve().parent
RAW = HERE / "data/motor_bench_run1.json"
OUT = HERE / "data/motor_model.json"
OLD = HERE.parents[1] / "pc/sim/motor_response.json"
CMDS = [30, 60, 120, 200]
STEP_MS = 2.0


# ---------------------------------------------------------------------------
# 資料
# ---------------------------------------------------------------------------

def trials(raw: dict, tags: set[str]) -> list[dict]:
    """每筆單顆馬達的量測 → 感測器更新點 (時間 ms, 角度)。被機構擋住沒到目標的，目標改成最後停住的角度。"""
    out = []
    for e in raw["log"]:
        r = e.get("result") or {}
        s = r.get("samples")
        if e["tag"] not in tags or not s or abs(r["targetDeg"] - r["startDeg"]) < 8:
            continue
        s = np.array(s, float)
        ticks = np.array([((s[i - 1, 0] + s[i, 0]) / 2, s[i, 1]) for i in range(1, len(s)) if s[i, 1] != s[i - 1, 1]])
        if len(ticks) < 2:
            continue
        start, goal = r["startDeg"], r["targetDeg"]
        if (ticks[-1, 1] - start) / (goal - start) < 0.3:       # 推不動
            continue
        blocked = abs(ticks[-1, 1] - goal) > 4
        out.append({"tag": e["tag"], "motor": e["motor"], "cmd": float(r["speed"]), "start": start,
                    "goal": ticks[-1, 1] if blocked else goal, "ticks": ticks, "endMs": float(s[-1, 0])})
    return out


# ---------------------------------------------------------------------------
# 模型
# ---------------------------------------------------------------------------

def speed_of(m: dict, cmd: float) -> float:
    if cmd < m.get("stallBelow", 0):
        return 0.0
    t = np.array(m["speed"], float)
    return float(cmd * t[0, 1] / t[0, 0]) if cmd <= t[0, 0] else float(np.interp(cmd, t[:, 0], t[:, 1]))


def curve(m: dict, cmd: float, start: float, goal: float, until_ms: float, delay_ms: float | None = None):
    """靜止起動的單一指令：回傳 (時間 ms, 角度)。tauMs = 0 就是舊的等速模型。"""
    t = np.arange(0, until_ms, STEP_MS)
    d = abs(goal - start)
    v, tau = speed_of(m, cmd), m.get("tauMs", 0) / 1000
    tt = np.maximum(0, (t - (m["delayMs"] if delay_ms is None else delay_ms)) / 1000)
    if v <= 0:
        x = np.zeros_like(tt)
    elif tau <= 0:
        x = np.minimum(d, v * tt)
    elif d <= v * tau:
        x = d * (1 - np.exp(-tt / tau))
    else:
        ts = (d - v * tau) / v
        x = np.where(tt < ts, v * tt, d - v * tau * np.exp(-(tt - ts) / tau))
    return t, start + np.sign(goal - start) * x


def old_model(m: int) -> dict:
    r = json.loads(OLD.read_text(encoding="utf-8"))["motors"][str(m)]
    return {"delayMs": r["delayMs"], "speed": r["speedTable"], "stallBelow": r["stallBelow"], "tauMs": 0}


# ---------------------------------------------------------------------------
# 擬合
# ---------------------------------------------------------------------------

def unpack(q, cmds, stall) -> dict:
    return {"delayMs": float(q[0]), "tauMs": float(q[1]), "stallBelow": stall,
            "speed": [[c, float(v)] for c, v in zip(cmds, q[2:])]}


def fit(ts: list[dict], stall: float) -> dict:
    cmds = sorted({x["cmd"] for x in ts if x["cmd"] >= stall})

    def resid(q):
        m = unpack(q, cmds, stall)
        return np.concatenate([np.interp(x["ticks"][:, 0], *curve(m, x["cmd"], x["start"], x["goal"], x["endMs"] + 50))
                               - x["ticks"][:, 1] for x in ts])

    q0 = [100, 60] + [c * 0.9 for c in cmds]
    r = least_squares(resid, q0, bounds=([0, 5] + [5] * len(cmds), [300, 400] + [500] * len(cmds)),
                      x_scale=[50, 50] + [50] * len(cmds))
    m = unpack(r.x, cmds, stall)
    best = 0.0
    for row in m["speed"]:                  # 指令越快，實際不會越慢
        best = row[1] = max(best, row[1])
    return m


def stall_of(raw: dict, motor: int) -> float:
    """指令低於這個速度時推不動（側舉慢速抬不起來）。"""
    bad = [e["speed"] for e in raw["log"] if e["tag"] == "speed" and e["motor"] == motor and e.get("result")
           and e["result"].get("samples") and abs(e["result"]["samples"][-1][1] - e["result"]["startDeg"]) < 3]
    return max(bad) + 1 if bad else 0


# ---------------------------------------------------------------------------
# 驗證
# ---------------------------------------------------------------------------

def crossing(t, x, start, goal, frac):
    f = (x - start) / (goal - start)
    return float(t[np.argmax(f >= frac)]) if (f >= frac).any() else None


def measured_crossing(x: dict, frac: float):
    """在兩個感測器更新點之間線性內插，量測的「走完 frac 行程」時間。"""
    tk = x["ticks"]
    f = (tk[:, 1] - x["start"]) / (x["goal"] - x["start"])
    if not (f >= frac).any():
        return None
    i = int(np.argmax(f >= frac))
    if i == 0:
        return float(tk[0, 0])
    return float(tk[i - 1, 0] + (frac - f[i - 1]) / (f[i] - f[i - 1]) * (tk[i, 0] - tk[i - 1, 0]))


def errors(m: dict, ts: list[dict]) -> dict:
    """time：每個感測器更新點（行程 10%~95%），模型走到同一角度的時間 − 實測時間。
    arrive：走完 90% 行程的時間差（「到位」；最後 1~2° 馬達常停不到，所以不用 100%）。"""
    time, arrive = [], []
    for x in ts:
        t, y = curve(m, x["cmd"], x["start"], x["goal"], x["endMs"] + 3000)
        for tm, pos in x["ticks"]:
            fr = (pos - x["start"]) / (x["goal"] - x["start"])
            if 0.1 <= fr <= 0.95:
                c = crossing(t, y, x["start"], x["goal"], fr)
                time.append(3000 if c is None else c - tm)
        a, b = crossing(t, y, x["start"], x["goal"], 0.9), measured_crossing(x, 0.9)
        if b is not None:
            arrive.append(3000 if a is None else a - b)
    return {"time": time, "arrive": arrive}


def summary(e: list[float]) -> str:
    a = np.abs(e)
    return f"中位數 {np.median(a):4.0f} ms、P95 {np.percentile(a, 95):4.0f} ms（偏差 {np.median(e):+4.0f}，n={len(a)}）"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--report", action="store_true", help="只印比較，不寫檔")
    a = ap.parse_args()
    raw = json.loads(RAW.read_text(encoding="utf-8"))
    speed = trials(raw, {"speed"})
    held = [x for x in trials(raw, {"limit", "limit-back", "multi1", "multi2", "multi3"})
            if abs(x["goal"] - x["start"]) <= 100]          # 跳舞用得到的行程；200° 的大迴轉見下方說明
    models, cv = {}, {"time": [], "arrive": []}
    for motor in range(1, 11):
        mine = [x for x in speed if x["motor"] == motor]
        stall = stall_of(raw, motor)
        models[motor] = fit(mine, stall)
        for i in range(len(mine)):                          # 留一筆交叉驗證
            rest = mine[:i] + mine[i + 1:]
            if any(x["cmd"] == mine[i]["cmd"] for x in rest):
                e = errors(fit(rest, stall), [mine[i]])
                cv["time"] += e["time"]
                cv["arrive"] += e["arrive"]

    def score(get, ts):
        out = {"time": [], "arrive": []}
        for motor in range(1, 11):
            e = errors(get(motor), [x for x in ts if x["motor"] == motor])
            out["time"] += e["time"]
            out["arrive"] += e["arrive"]
        return out

    rows = [("舊模型，轉速測試（擬合用的資料）", score(old_model, speed)),
            ("新模型，轉速測試（擬合用的資料）", score(models.get, speed)),
            ("新模型，留一筆交叉驗證", cv),
            ("舊模型，沒用來擬合的測試（限位、多顆同時）", score(old_model, held)),
            ("新模型，沒用來擬合的測試（限位、多顆同時）", score(models.get, held))]
    for name, e in rows:
        print(f"{name}\n  到位（90% 行程）時間差 {summary(e['arrive'])}\n  每個更新點的時間差     {summary(e['time'])}")
    print("\n馬達 | 起動延遲 ms | 趨近時間常數 ms | 實際轉速 °/s（指令 30/60/120/200）")
    for motor, m in models.items():
        sp = " / ".join(f"{v:.0f}" for _, v in m["speed"])
        print(f"M{motor} | {m['delayMs']:.0f} | {m['tauMs']:.0f} | {sp}" + (f"（低於 {m['stallBelow']:.0f} 推不動）" if m["stallBelow"] else ""))
    if not a.report:
        out = {"source": RAW.name, "note": "fit_motors.py 由感測器更新點擬合；說明見 fit_motors.py 開頭",
               "motors": {str(k): {"delayMs": round(v["delayMs"]), "tauMs": round(v["tauMs"]),
                                   "stallBelow": v["stallBelow"],
                                   "speed": [[c, round(s, 1)] for c, s in v["speed"]]} for k, v in models.items()}}
        OUT.write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
        print("wrote", OUT)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
