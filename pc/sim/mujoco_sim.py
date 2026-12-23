"""用 MuJoCo 播放 dance_script.json（pybullet_sim.py 的 MuJoCo 版，輸出格式相同）。

    python mujoco_sim.py ../out/rtmlib_demo/dance_script.json                  # 無視窗，輸出 sim_result.json
    python mujoco_sim.py ../out/rtmlib_demo/dance_script.json --gui            # 開 MuJoCo 視窗即時播放
    python mujoco_sim.py ../out/rtmlib_demo/dance_script.json --video sim.mp4  # 離屏錄影（需 imageio[ffmpeg]）
    python mujoco_sim.py ... --ideal                                           # 不套實機馬達模型

做了什麼（和 pybullet_sim.py 一致，結果可以直接給 camera_check.py / build_report.py 用）：
1. build_mjcf.py 由 pc/report/kebbi.glb 產生 MJCF（10 顆 hinge，套實機到得了的角度範圍）
2. 依腳本時間送位置指令。預設套實機馬達模型（motor_model.py / motor_response.json）：
   每顆延遲 delayMs 才開始動、設定點以實測的「指令 → 實際」轉速移向目標（相當於 PyBullet 的 maxVelocity），
   position 致動器（力矩上限 TORQUE_LIMIT）追設定點；預備時間先擺到第一步的姿勢
3. 每 1/30 秒記錄實際角度，並用 mj_geomDistance（凸包）偵測新出現的自碰撞（排除站姿本來就接觸的零件對）
4. 輸出：追蹤誤差、超過馬達速度上限的指令數、新出現的碰撞、frames

限制：質量、力矩上限是估計值（官方沒公開）；碰撞用凸包近似，凹形零件會偏保守。
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path

import mujoco
import numpy as np

import motor_model
from build_mjcf import TORQUE_LIMIT, build
from build_urdf import MOTORS

HERE = Path(__file__).resolve().parent
LOG_DT = 1.0 / 30.0
PENETRATION_M = 0.003       # 穿透超過 3 mm 才算碰撞


def load_model():
    model = mujoco.MjModel.from_xml_path(str(build()))
    data = mujoco.MjData(model)
    joints = {}      # motor id → (qpos adr, dof adr, actuator id)
    for mid, (jn, *_rest) in MOTORS.items():
        j = mujoco.mj_name2id(model, mujoco.mjtObj.mjOBJ_JOINT, jn)
        a = mujoco.mj_name2id(model, mujoco.mjtObj.mjOBJ_ACTUATOR, f"m{mid}_{jn}")
        if j >= 0 and a >= 0:
            joints[mid] = (model.jnt_qposadr[j], model.jnt_dofadr[j], a)
    return model, data, joints


def group_of(body: str) -> str:
    if body.startswith("left_"):
        return "L"
    if body.startswith("right_"):
        return "R"
    if body.startswith(("face", "head", "neck", "led_head", "sensor_")):
        return "H"
    return "B"


def candidate_pairs(model) -> list[tuple[int, int]]:
    """有網格的零件中，屬於不同群組（身體/頭/左臂/右臂）的配對。群組依零件所在的 body 名稱判斷。"""
    def body_name(g):
        return mujoco.mj_id2name(model, mujoco.mjtObj.mjOBJ_BODY, model.geom_bodyid[g]) or ""

    meshes = [g for g in range(model.ngeom) if model.geom_type[g] == mujoco.mjtGeom.mjGEOM_MESH]
    return [(a, b) for k, a in enumerate(meshes) for b in meshes[k + 1:]
            if group_of(body_name(a)) != group_of(body_name(b))]


def contact_pairs(model, data, pairs, min_depth=0.0) -> dict[tuple[str, str], float]:
    out = {}
    fromto = np.zeros(6)
    for a, b in pairs:
        dist = mujoco.mj_geomDistance(model, data, a, b, 0.01, fromto)
        depth = -dist
        if depth > 0 and depth >= min_depth:
            key = tuple(sorted((mujoco.mj_id2name(model, mujoco.mjtObj.mjOBJ_GEOM, a),
                                mujoco.mj_id2name(model, mujoco.mjtObj.mjOBJ_GEOM, b))))
            out[key] = max(out.get(key, 0.0), depth)
    return out


def run(script_path: Path, gui: bool, out_path: Path, ideal: bool = False, video: Path | None = None) -> dict:
    script = json.loads(script_path.read_text(encoding="utf-8"))
    model, data, joints = load_model()
    mm = None if ideal else motor_model.load()
    dt = model.opt.timestep

    def deg_to_rad(motor, deg):
        return math.radians(deg) * MOTORS[motor][3]

    def rad_to_deg(motor, rad):
        return math.degrees(rad) * MOTORS[motor][3]

    def set_pose(m, rad):
        q, v, a = joints[m]
        data.qpos[q] = rad
        data.qvel[v] = 0.0
        data.ctrl[a] = rad

    steps = sorted(script["steps"], key=lambda s: s["t"])
    mujoco.mj_forward(model, data)
    pairs = candidate_pairs(model)
    baseline = set(contact_pairs(model, data, pairs))  # 站姿本來就接觸的零件對

    # 送到馬達的指令：(生效時間, 馬達, 角度, 速度 °/s)。有模型時延遲 delayMs、速度換成實測轉速
    motor_cmds = []
    preset = mm and steps and steps[0]["t"] <= 0   # 實機播放器在預備時間就先擺到第一步的姿勢
    last_cmd = {}
    for k, s in enumerate(steps):
        ts = s["t"] / 1000.0
        for c in s["cmds"]:
            m = c["motor"]
            if m not in joints:
                continue
            if preset and k == 0:
                set_pose(m, deg_to_rad(m, c["deg"]))
                continue
            if mm:
                since = ts - last_cmd[m] if m in last_cmd else None
                motor_cmds.append((ts + motor_model.delay_s(mm, m, since), m, c["deg"],
                                   motor_model.actual_speed(mm, m, min(c["speed"], MOTORS[m][4]))))
            else:
                motor_cmds.append((ts, m, c["deg"], min(c["speed"], MOTORS[m][4])))
            last_cmd[m] = ts
    motor_cmds.sort(key=lambda x: x[0])
    mujoco.mj_forward(model, data)

    # 設定點：每顆馬達從目前設定點以 speed 的速度移向目標（等同 PyBullet POSITION_CONTROL 的 maxVelocity）
    setpoint = {m: float(data.qpos[q]) for m, (q, _, _) in joints.items()}
    goal = dict(setpoint)
    rate = {m: 0.0 for m in joints}

    duration = script["durationMs"] / 1000.0
    target = {m: 0.0 for m in joints}
    if preset:
        for c in steps[0]["cmds"]:
            if c["motor"] in joints:
                target[c["motor"]] = c["deg"]
    frames, err_sum, err_max, err_n = [], {m: 0.0 for m in joints}, {m: 0.0 for m in joints}, 0
    over_speed, collisions = {}, {}
    si = ci = 0
    t, next_log = 0.0, 0.0

    viewer = renderer = writer = None
    if gui:
        from mujoco import viewer as mj_viewer
        viewer = mj_viewer.launch_passive(model, data)
    if video:
        import imageio
        renderer = mujoco.Renderer(model, 480, 640)
        writer = imageio.get_writer(str(video), fps=round(1 / LOG_DT))
    t0 = time.time()

    while t <= duration + 1.0:
        while si < len(steps) and steps[si]["t"] / 1000.0 <= t:
            for c in steps[si]["cmds"]:
                m = c["motor"]
                if m not in joints:
                    continue
                target[m] = c["deg"]    # 腳本想要的角度（追蹤誤差以這個為準）
                if c["speed"] > MOTORS[m][4]:
                    over_speed[m] = over_speed.get(m, 0) + 1
            si += 1
        while ci < len(motor_cmds) and motor_cmds[ci][0] <= t:
            _, m, deg, speed = motor_cmds[ci]
            q = joints[m][0]
            setpoint[m] = float(data.qpos[q])           # 新指令從目前實際角度出發
            goal[m] = deg_to_rad(m, deg)
            rate[m] = math.radians(max(0.1, speed))
            ci += 1
        for m, (_, _, a) in joints.items():
            step = rate[m] * dt
            setpoint[m] += max(-step, min(step, goal[m] - setpoint[m]))
            data.ctrl[a] = setpoint[m]
        mujoco.mj_step(model, data)
        t += dt
        if viewer is not None:
            if not viewer.is_running():
                break
            viewer.sync()
            time.sleep(max(0.0, t - (time.time() - t0)))
        if t >= next_log:
            next_log += LOG_DT
            actual = {m: rad_to_deg(m, float(data.qpos[q])) for m, (q, _, _) in joints.items()}
            frames.append({"t": round(t * 1000), "actual": {str(m): round(a, 2) for m, a in actual.items()}})
            for m in joints:
                e = abs(actual[m] - target[m])
                err_sum[m] += e
                err_max[m] = max(err_max[m], e)
            err_n += 1
            for pair, depth in contact_pairs(model, data, pairs, PENETRATION_M).items():
                if pair in baseline:
                    continue
                d = collisions.setdefault(pair, {"frames": 0, "max_depth_mm": 0.0, "first_ms": round(t * 1000)})
                d["frames"] += 1
                d["max_depth_mm"] = max(d["max_depth_mm"], round(depth * 1000, 1))
            if writer is not None:
                renderer.update_scene(data, camera="front")
                writer.append_data(renderer.render())

    if viewer is not None:
        viewer.close()
    if writer is not None:
        writer.close()
    result = {
        "script": script.get("name"), "duration_ms": script["durationMs"],
        "tracking": {MOTORS[m][0]: {"motor": m, "mean_abs_err_deg": round(err_sum[m] / max(1, err_n), 2),
                                    "max_err_deg": round(err_max[m], 1)} for m in joints},
        "commands_over_velocity_limit": {MOTORS[m][0]: n for m, n in over_speed.items()},
        "new_collisions": [{"pair": list(k), **v} for k, v in sorted(collisions.items(), key=lambda kv: -kv[1]["frames"])],
        "baseline_contact_pairs": len(baseline),
        "torque_limit_nm": TORQUE_LIMIT,
        "motor_model": "measured" if mm else "ideal",
        "engine": f"mujoco {mujoco.__version__}",
        "frames": frames,
    }
    out_path.write_text(json.dumps(result, ensure_ascii=False), encoding="utf-8")
    return result


def main() -> None:
    ap = argparse.ArgumentParser(description="MuJoCo 播放 dance_script.json")
    ap.add_argument("script", type=Path)
    ap.add_argument("--gui", action="store_true")
    ap.add_argument("--video", type=Path, help="離屏錄成 mp4（30 fps，front 相機）")
    ap.add_argument("--out", type=Path, default=HERE / "sim_result.json")
    ap.add_argument("--ideal", action="store_true", help="不套實機馬達模型：指令即時生效、照指令速度")
    a = ap.parse_args()
    r = run(a.script, a.gui, a.out, ideal=a.ideal, video=a.video)
    print(f"[{r['engine']}] simulated {r['duration_ms'] / 1000:.1f}s, frames={len(r['frames'])}, "
          f"motor model: {r['motor_model']}")
    for name, s in r["tracking"].items():
        print(f"  {name:18s} mean err {s['mean_abs_err_deg']:6.2f}°  max {s['max_err_deg']:6.1f}°")
    print("over velocity limit:", r["commands_over_velocity_limit"] or "none")
    print(f"new collisions: {len(r['new_collisions'])} (baseline pairs ignored: {r['baseline_contact_pairs']})")
    for c in r["new_collisions"][:8]:
        print(f"  {c['pair'][0]} x {c['pair'][1]}: {c['frames']} frames, max {c['max_depth_mm']} mm, first {c['first_ms']} ms")
    print("wrote", a.out)


if __name__ == "__main__":
    main()
