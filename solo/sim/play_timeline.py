"""用 MuJoCo 播放演出檔（SoloCli 或 App 產生的 kebbi-timeline JSON），檢查跟不跟得上、會不會撞。

    python solo/sim/play_timeline.py out.json                                   # 只印數字
    python solo/sim/play_timeline.py out.json --video sim.mp4                   # 錄影
    python solo/sim/play_timeline.py out.json --source dance.mp4 --poses p.json --video compare.mp4   # 和原影片並排
    python solo/sim/play_timeline.py dance_script.json ...                      # 舊流程的腳本也能播，用來比較

和規劃時的模型是分開寫的：這裡多了慣量、重力、力矩上限（MuJoCo），碰撞用零件的 3D 網格（凸包）而不是膠囊。
馬達模型讀 solo/library/data/motor_model.json（fit_motors.py 由實測擬合）：延遲 → 等速 → 最後幾度指數趨近。
演出檔的指令時間可以是負的（影片開始前就先送，抵銷起動延遲），模擬從最早的指令開始跑。
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import mujoco
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "library"))
from kebbi_model import ARM, REPO, Kebbi  # noqa: E402

RESPONSE = json.loads((REPO / "solo/library/data/motor_model.json").read_text(encoding="utf-8"))["motors"]
MOVING_DELAY_S, MOVING_WINDOW_S = 0.035, 0.4
LOG_DT = 1 / 50
IDS = range(1, 11)


def load(path: Path) -> dict:
    """統一成 {duration, start, cmds:[(秒, 馬達, 角度, 速度)], target, actions, stats}。"""
    d = json.loads(path.read_text(encoding="utf-8"))
    if d.get("format") == "kebbi-timeline":
        t = d.get("target")
        return {"duration": d["durationMs"] / 1000, "rate": d["rate"], "start": d["start"],
                "cmds": [(c[0] / 1000, *c[1:]) for c in d["cmds"]], "actions": d["actions"],
                "target": (t["stepMs"] / 1000, np.array(t["q"])) if t else None}
    steps = sorted(d["steps"], key=lambda s: s["t"])          # 舊格式 dance_script.json
    start = [0.0] * 10
    for c in steps[0]["cmds"]:
        start[c["motor"] - 1] = c["deg"]
    cmds = [(s["t"] / 1000, c["motor"], c["deg"], c["speed"]) for s in steps[1:] for c in s["cmds"]]
    return {"duration": d["durationMs"] / 1000, "rate": 1.0, "start": start, "cmds": cmds, "actions": [], "target": None}


def schedule(cmds) -> list[tuple[float, int, float, float]]:
    """指令 → (生效時間, 馬達, 角度, 實際轉速, 趨近時間常數秒)。"""
    last_sent, last_eff, out = {}, {}, []
    for t, m, deg, speed in sorted(cmds):
        r = RESPONSE[str(m)]
        moving = m in last_sent and t - last_sent[m] < MOVING_WINDOW_S
        eff = max(t + (MOVING_DELAY_S if moving else r["delayMs"] / 1000), last_eff.get(m, -1e9))
        table = np.array(r["speed"], float)
        actual = 0.0 if speed < r["stallBelow"] else (
            speed * table[0, 1] / table[0, 0] if speed < table[0, 0] else np.interp(speed, table[:, 0], table[:, 1]))
        out.append((eff, m, deg, float(actual), r["tauMs"] / 1000))
        last_sent[m], last_eff[m] = t, eff
    return sorted(out)


def simulate(show: dict, on_frame=None, fps: float = 0) -> dict:
    k = Kebbi()
    model, data = k.model, k.data
    k.set_pose(dict(zip(IDS, show["start"])))
    setpoint = np.array(show["start"], float)
    goal, rate, tau = setpoint.copy(), np.zeros(10), np.full(10, 1e-3)
    sign = np.array([k.sign[m] for m in IDS])
    act = [k.act[m] for m in IDS]
    queue, qi = schedule(show["cmds"]), 0
    dt = model.opt.timestep
    log, worst, hits = [], (1.0, None, 0.0), {}
    next_log = next_frame = 0.0
    first = min([0.0] + [c[0] for c in show["cmds"]])
    for i in range(int(first / dt) - 1, int((show["duration"] + 0.5) / dt)):
        t = i * dt
        while qi < len(queue) and queue[qi][0] <= t:
            _, m, deg, speed, tau[m - 1] = queue[qi]
            goal[m - 1], rate[m - 1] = deg, speed
            qi += 1
        err = goal - setpoint
        v = np.minimum(rate, np.abs(err) / np.maximum(tau, 1e-3))     # 最後幾度指數趨近
        setpoint += np.clip(err, -v * dt, v * dt)
        if t < 0:
            mujoco.mj_step(model, data)
            continue
        data.ctrl[act] = np.radians(setpoint) * sign
        if t >= next_log:
            next_log += LOG_DT
            log.append(list(k.degrees().values()))
            for pairs, limit in ((k.limb_pairs, 0.0), (k.head_pairs, 0.0)):
                d, who = k.clearance(pairs)
                if pairs is k.limb_pairs and d < worst[0]:
                    worst = (d, who, t)
                if d < limit:
                    h = hits.setdefault(who, {"frames": 0, "mm": 0.0, "first": round(t, 2)})
                    h["frames"] += 1
                    h["mm"] = max(h["mm"], round(-d * 1000, 1))
        if on_frame and t >= next_frame:
            next_frame += 1 / fps
            on_frame(k, t)
        mujoco.mj_step(model, data)
    return {"dt": LOG_DT, "q": np.array(log), "clearance": worst, "hits": hits, "kebbi": k}


def tracking(show: dict, log: dict) -> tuple[float, int]:
    """和目標軌跡的平均誤差（只算有在動的馬達），以及整體落後幾 ms。"""
    step, target = show["target"]
    tt = np.arange(len(target)) * step
    n = int(show["duration"] / LOG_DT)
    q, t = log["q"][:n], np.arange(n) * LOG_DT
    active = np.ptp(target, axis=0) >= 5
    if not active.any():
        return 0.0, 0

    def err(shift):
        ref = np.stack([np.interp(t - shift, tt, target[:, m]) for m in range(10)], 1)
        return np.abs(q[:, active] - ref[:, active]).mean()

    shifts = np.arange(-0.2, 0.41, 0.01)
    return float(err(0)), int(round(1000 * shifts[np.argmin([err(s) for s in shifts])]))


def person_arms(poses: dict, rate: float, mirror: bool = False):
    """影片中的人：每隻手上臂、前臂在畫面上的角度（度，外 = 0、上 = 90）與是否可信。直接用原始關鍵點，不經過 App 的清理。"""
    out = {}
    t = np.array([f["t"] for f in poses["frames"]]) / 1000 / rate
    kp = np.array([f["k"] for f in poses["frames"]])
    facing = np.sign(kp[:, 5, 0] - kp[:, 6, 0])
    width = np.hypot(kp[:, 5, 0] - kp[:, 6, 0], kp[:, 5, 1] - kp[:, 6, 1])
    for side, (s, e, w), sg in (("L", (5, 7, 9), 1), ("R", (6, 8, 10), -1)):
        for name, a, b in (("upper", s, e), ("fore", e, w)):
            v = (kp[:, b, :2] - kp[:, a, :2]) * np.stack([facing * sg, -np.ones(len(kp))], 1)
            ok = (kp[:, [a, b, 5, 6], 2] > 0.3).all(1) & (np.hypot(*v.T) > 0.35 * width)   # 正對鏡頭伸過來的手沒有平面角度
            out[{"L": "R", "R": "L"}[side] if mirror else side, name] = (t, np.degrees(np.arctan2(v[:, 1], v[:, 0])), ok)
    return out


def robot_arms(log: dict):
    k = log["kebbi"]
    out = {(s, n): [] for s in ARM for n in ("upper", "fore")}
    for q in log["q"]:
        k.set_pose(dict(zip(IDS, q)))
        for s, side in (("L", "left"), ("R", "right")):
            p = [k.data.xpos[k.model.body(f"{side}_{b}").id] for b in ("shoulder_x", "elbow_y", "end")]
            for n, a, b in (("upper", p[0], p[1]), ("fore", p[1], p[2])):
                v = b - a
                out[s, n].append(np.degrees(np.arctan2(v[2], v[1] * (1 if s == "L" else -1))))
    return {key: np.array(v) for key, v in out.items()}


def likeness(person, robot) -> dict:
    """人和機器人在畫面上的手臂角度差（度）中位數，以及機器人落後幾 ms。"""
    def diff(shift):
        d = []
        for key, (t, a, ok) in person.items():
            idx = np.round((t + shift) / LOG_DT).astype(int)
            use = ok & (idx >= 0) & (idx < len(robot[key]))
            d.append(np.abs((robot[key][idx[use]] - a[use] + 180) % 360 - 180))
        return np.concatenate(d)

    now = diff(0.0)
    if len(now) < 40:
        return {}
    shifts = np.arange(-0.3, 0.61, 0.02)
    return {"median": float(np.median(now)), "p80": float(np.percentile(now, 80)), "n": len(now),
            "lagMs": int(round(1000 * shifts[np.argmin([diff(s).mean() for s in shifts])]))}


class Recorder:
    """錄影；有 --source 時左邊放原影片（含骨架），右邊放模擬。"""

    EDGES = [(5, 7), (7, 9), (6, 8), (8, 10), (5, 6), (5, 11), (6, 12), (11, 12)]

    def __init__(self, path: Path, show: dict, source: Path | None, poses: dict | None, fps: int = 25):
        import cv2
        import imageio
        self.cv2, self.show, self.poses, self.fps = cv2, show, poses, fps
        self.cap = cv2.VideoCapture(str(source)) if source else None
        self.src_fps = self.cap.get(cv2.CAP_PROP_FPS) if source else 0
        self.pos, self.frame = -1, None
        self.out = imageio.get_writer(str(path), fps=fps, quality=7, macro_block_size=2)
        self.ren = None
        self.cam = mujoco.MjvCamera()
        self.cam.lookat, self.cam.distance, self.cam.azimuth, self.cam.elevation = [0, 0, 0.2], 0.72, 180, -5

    def __call__(self, k: Kebbi, t: float) -> None:
        cv2 = self.cv2
        if self.ren is None:
            k.model.vis.headlight.ambient[:] = 0.45
            self.ren = mujoco.Renderer(k.model, 360, 480)
        self.ren.update_scene(k.data, self.cam)
        im = self.ren.render().copy()
        name = next((a["move"] for a in self.show["actions"] if a["from"] <= t * 1000 < a["to"]), "")
        cv2.putText(im, f"Kebbi (MuJoCo) {t:4.1f}s {name}", (8, 20), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (255, 255, 255), 1)
        if self.cap:
            im = np.hstack([self.source_frame(t * self.show["rate"]), im])
        self.out.append_data(im)

    def source_frame(self, t: float) -> np.ndarray:
        cv2 = self.cv2
        want = int(t * self.src_fps)
        while self.pos < want:
            ok, f = self.cap.read()
            if not ok:
                break
            self.pos, self.frame = self.pos + 1, f
        f = self.frame.copy()
        if self.poses:
            fr = min(self.poses["frames"], key=lambda p: abs(p["t"] - t * 1000))["k"]
            for a, b in self.EDGES:
                if min(fr[a][2], fr[b][2]) > 0.3:
                    cv2.line(f, *[tuple(int(v) for v in fr[i][:2]) for i in (a, b)], (80, 255, 80), 3)
        h = 360
        f = cv2.resize(f, (int(f.shape[1] * h / f.shape[0]) // 2 * 2, h))
        return f[:, :, ::-1]

    def close(self) -> None:
        self.out.close()
        if self.ren:
            self.ren.close()


def main() -> int:
    ap = argparse.ArgumentParser(description="MuJoCo 播放 Kebbi 演出檔")
    ap.add_argument("timeline", type=Path)
    ap.add_argument("--video", type=Path)
    ap.add_argument("--source", type=Path, help="原影片，錄影時並排")
    ap.add_argument("--poses", type=Path, help="關鍵點 JSON，計算像不像")
    ap.add_argument("--mirror", action="store_true", help="演出是鏡像的（互動模式）")
    ap.add_argument("--json", type=Path, help="把數字寫成 JSON")
    a = ap.parse_args()
    show = load(a.timeline)
    poses = json.loads(a.poses.read_text(encoding="utf-8")) if a.poses else None
    rec = Recorder(a.video, show, a.source, poses) if a.video else None
    log = simulate(show, rec, rec.fps if rec else 0)
    if rec:
        rec.close()
    d, who, t = log["clearance"]
    res = {"name": a.timeline.stem, "seconds": show["duration"], "rate": show["rate"], "cmds": len(show["cmds"]),
           "clearanceMm": round(d * 1000, 1), "clearancePair": who, "clearanceAt": round(t, 2),
           "collisions": [{"pair": p, **h} for p, h in log["hits"].items()]}
    if show["target"]:
        res["trackErrDeg"], res["trackLagMs"] = tracking(show, log)
    if poses:
        res["likeness"] = likeness(person_arms(poses, show["rate"], a.mirror), robot_arms(log))
    print(json.dumps(res, ensure_ascii=False))
    if a.json:
        a.json.write_text(json.dumps(res, ensure_ascii=False), encoding="utf-8")
    return 1 if res["collisions"] else 0


if __name__ == "__main__":
    sys.exit(main())
