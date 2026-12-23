"""底盤驗證：用另外寫的一份模型重播演出檔裡的底盤指令，檢查速度、範圍、停車，並錄影。

    python solo/sim/play_base.py dance.json                                         # 只印數字
    python solo/sim/play_base.py dance.json --video base.mp4 --source 影片.mp4        # 原影片｜MuJoCo｜俯視圖

演出檔是 SoloCli 加 --base 產生的（或 App 存的 last_timeline.json），底盤指令在 "base" 欄位。
規則和 core 的 BaseSim 相同（延遲 → 有限加速度 → 積分），但這裡獨立實作，兩邊的路徑差太多就代表有一邊寫錯。
手臂照 play_timeline.py 的方式模擬；Kebbi 的身體依底盤位置在 MuJoCo 裡平移、旋轉（運動學，不模擬輪子打滑）。
有違規（超速、超出範圍、最後沒停）時結束碼是 1。
"""
from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))

DT = 0.01
# Kebbi 的身體半徑與手臂伸直時離中心多遠（m），由 MuJoCo 模型的網格量得
BODY, REACH = 0.11, 0.17


def base_path(spec: dict, cmds: list, seconds: float) -> np.ndarray:
    """指令 → 每 10 ms 的 [t, x, y, 朝向°, v, w]。"""
    lat = spec["latencyMs"] / 1000
    pend = sorted((c[0] / 1000 + lat, c[1], c[2]) for c in cmds)
    x = y = th = v = w = cv = cw = 0.0
    out, i = [], 0
    for k in range(int(seconds / DT) + 1):
        t = k * DT
        while i < len(pend) and pend[i][0] <= t + 1e-9:
            _, cv, cw = pend[i]
            i += 1
        v0, w0 = v, w
        v += float(np.clip(cv - v, -spec["linearAccel"] * DT, spec["linearAccel"] * DT))
        w += float(np.clip(cw - w, -spec["angularAccel"] * DT, spec["angularAccel"] * DT))
        vm, wm = (v0 + v) / 2, (w0 + w) / 2
        mid = math.radians(th + wm * DT / 2)
        x += vm * DT * math.cos(mid)
        y += vm * DT * math.sin(mid)
        th += wm * DT
        out.append((t + DT, x, y, th, v, w))
    return np.array(out)


def check(base: dict, path: np.ndarray) -> dict:
    spec, cmds = base["spec"], base["cmds"]
    dist = np.hypot(path[:, 1], path[:, 2])
    v = np.array([c[1] for c in cmds]) if cmds else np.zeros(1)
    w = np.array([c[2] for c in cmds]) if cmds else np.zeros(1)
    problems = []
    if np.abs(v).max() > min(spec["maxLinear"], 0.2) + 1e-3:
        problems.append(f"前後速度 {np.abs(v).max():.3f} m/s 超過上限")
    if np.abs(w).max() > min(spec["maxAngular"], 30) + 0.05:
        problems.append(f"轉速 {np.abs(w).max():.1f}°/s 超過上限")
    if dist.max() > spec["radius"] + 0.002:
        problems.append(f"離原點 {dist.max():.3f} m 超過範圍 {spec['radius']} m")
    if np.abs(path[:, 3]).max() > spec["maxYaw"] + 0.2:
        problems.append(f"朝向偏 {np.abs(path[:, 3]).max():.1f}° 超過 {spec['maxYaw']}°")
    if cmds and (cmds[-1][1] != 0 or cmds[-1][2] != 0):
        problems.append("最後一個指令不是停")
    if abs(path[-1, 4]) > 1e-3 or abs(path[-1, 5]) > 0.05:
        problems.append("結束時還在動")
    res = {"cmds": len(cmds), "maxDistanceM": round(float(dist.max()), 3),
           "maxHeadingDeg": round(float(np.abs(path[:, 3]).max()), 1),
           "maxSpeed": round(float(np.abs(path[:, 4]).max()), 3), "maxTurnRate": round(float(np.abs(path[:, 5]).max()), 1),
           "endDistanceM": round(float(dist[-1]), 3), "endHeadingDeg": round(float(path[-1, 3]), 1),
           "problems": problems}
    planned = np.array(base.get("path") or [])
    if len(planned):
        step = base.get("stepMs", 100) / 1000
        n = min(len(planned), int(path[-1, 0] / step))
        idx = np.clip(np.round(np.arange(n) * step / DT).astype(int) - 1, 0, len(path) - 1)
        d_pos = np.hypot(planned[:n, 0] - path[idx, 1], planned[:n, 1] - path[idx, 2])
        d_th = np.abs(planned[:n, 2] - path[idx, 3])
        res["vsJava"] = {"posMm": round(float(d_pos.max()) * 1000, 1), "headingDeg": round(float(d_th.max()), 2)}
        if d_pos.max() > 0.01 or d_th.max() > 1.0:
            problems.append("和 Java 的預測路徑差太多")
    target = np.array(base.get("target") or [])
    if len(target):
        step = base.get("stepMs", 100) / 1000
        idx = np.clip(np.round(np.arange(len(target)) * step / DT).astype(int) - 1, 0, len(path) - 1)
        res["headingErrDeg"] = round(float(np.abs(target[:, 1] - path[idx, 3]).mean()), 2)
        # 底盤落後目標多久：試不同的時間差，取誤差最小的
        best = min(range(0, 1001, 20), key=lambda ms: np.abs(
            np.interp(np.arange(len(target)) * step - ms / 1000, np.arange(len(target)) * step, target[:, 1])
            - path[idx, 3]).mean())
        res["lagMs"] = best
    return res


class TopView:
    """俯視圖：灰圈 = 移動範圍（Kebbi 中心），紅圈 = 加上身體與手臂要淨空的範圍，藍箭頭 = 目標朝向，橘色 = Kebbi。"""

    def __init__(self, base: dict, size: int = 360):
        self.base, self.size = base, size
        # 畫面涵蓋「範圍 + Kebbi 的身體與手臂」，看得出實際需要淨空多大
        self.scale = size * 0.42 / (max(0.1, base["spec"]["radius"]) + REACH)

    def px(self, x, y):
        # 畫面上方 = Kebbi 的正前方（觀眾），右邊 = Kebbi 的右邊
        return int(self.size / 2 - y * self.scale), int(self.size * 0.55 - x * self.scale)

    def draw(self, path: np.ndarray, t: float) -> np.ndarray:
        import cv2
        im = np.full((self.size, self.size, 3), 24, np.uint8)
        c = self.px(0, 0)
        cv2.circle(im, c, int(self.base["spec"]["radius"] * self.scale), (90, 90, 90), 1, cv2.LINE_AA)
        cv2.putText(im, "audience", (self.size // 2 - 34, 16), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (150, 150, 150), 1)
        k = min(len(path) - 1, int(t / DT))
        pts = np.array([self.px(p[1], p[2]) for p in path[: k + 1: 5]], np.int32)
        if len(pts) > 1:
            cv2.polylines(im, [pts], False, (60, 140, 230), 1, cv2.LINE_AA)
        target = self.base.get("target") or []
        if target:
            i = min(len(target) - 1, int(t / (self.base.get("stepMs", 100) / 1000)))
            a = math.radians(target[i][1])
            end = self.px(target[i][0] + 0.6 * self.base["spec"]["radius"] * math.cos(a),
                          0.6 * self.base["spec"]["radius"] * math.sin(a))
            cv2.arrowedLine(im, self.px(target[i][0], 0), end, (230, 160, 60), 1, cv2.LINE_AA, tipLength=0.15)
        x, y, th = path[k, 1], path[k, 2], math.radians(path[k, 3])
        nose = self.px(x + BODY * 1.4 * math.cos(th), y + BODY * 1.4 * math.sin(th))
        cv2.circle(im, c, int((self.base["spec"]["radius"] + REACH) * self.scale), (60, 60, 140), 1, cv2.LINE_AA)
        cv2.circle(im, self.px(x, y), int(BODY * self.scale), (40, 150, 255), 2, cv2.LINE_AA)
        lx, ly = -REACH * math.sin(th), REACH * math.cos(th)
        cv2.line(im, self.px(x + lx, y + ly), self.px(x - lx, y - ly), (40, 150, 255), 1, cv2.LINE_AA)
        cv2.line(im, self.px(x, y), nose, (40, 150, 255), 2, cv2.LINE_AA)
        cv2.putText(im, f"x {x * 100:+.0f} cm  heading {path[k, 3]:+.0f} deg", (8, self.size - 12),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.45, (220, 220, 220), 1)
        return im[:, :, ::-1]


def main() -> int:
    ap = argparse.ArgumentParser(description="底盤指令驗證與錄影")
    ap.add_argument("timeline", type=Path)
    ap.add_argument("--video", type=Path)
    ap.add_argument("--source", type=Path, help="原影片，錄影時放在左邊")
    ap.add_argument("--json", type=Path)
    a = ap.parse_args()
    doc = json.loads(a.timeline.read_text(encoding="utf-8"))
    base = doc.get("base")
    if not base:
        print("演出檔裡沒有底盤指令（SoloCli 要加 --base）")
        return 1
    seconds = base["durationMs"] / 1000 + 3
    path = base_path(base["spec"], base["cmds"], seconds)
    res = check(base, path)

    if a.video:
        import mujoco
        from play_timeline import Recorder, load, simulate
        show = load(a.timeline)
        rec = Recorder(a.video, show, a.source, None)
        rec.cam.lookat[:] = [0.05, 0, 0.18]
        rec.cam.distance, rec.cam.azimuth, rec.cam.elevation = 1.25, 180, -22
        top = TopView(base)
        moved = {}

        def frame(k, t):
            m = k.model
            if not moved:
                b = m.body("base_link").id
                moved.update(id=b, pos=m.body_pos[b].copy(), quat=m.body_quat[b].copy())
            i = min(len(path) - 1, int(t / DT))
            x, y, th = path[i, 1], path[i, 2], math.radians(path[i, 3])
            q = np.array([math.cos(th / 2), 0, 0, math.sin(th / 2)])
            m.body_pos[moved["id"]] = moved["pos"] + [x, y, 0]
            out = np.zeros(4)
            mujoco.mju_mulQuat(out, q, moved["quat"])
            m.body_quat[moved["id"]] = out
            mujoco.mj_kinematics(m, k.data)
            rec.append_hook = top.draw(path, t)
            rec(k, t)

        # Recorder 每幀寫一次；在它寫入前把俯視圖接在右邊
        original = rec.out.append_data
        rec.out.append_data = lambda im: original(np.hstack([im, rec.append_hook]))
        simulate(show, frame, rec.fps)
        rec.close()
        res["video"] = str(a.video)

    print(json.dumps(res, ensure_ascii=False))
    if a.json:
        a.json.write_text(json.dumps(res, ensure_ascii=False), encoding="utf-8")
    return 1 if res["problems"] else 0


if __name__ == "__main__":
    sys.exit(main())
