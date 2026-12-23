"""產生 Kebbi 動作庫：kebbi_motion_library.json（App 直接讀這個檔）。

    python solo/library/build_library.py            # 產生動作庫、說明表與總覽圖
    python solo/library/build_library.py --no-image # 不畫圖（沒有 OpenGL 時）

內容：
  motors      10 顆馬達的限位、起動延遲、「指令速度 → 實際轉速」、趨近時間常數（fit_motors.py 由實測擬合的 data/motor_model.json）
  kinematics  手臂與頭的關節位置／轉軸（由官方 3D 模型取出），App 用它做正向運動學
  sdf         底座、頭的距離場（1 cm 格），App 用它在送指令前檢查會不會撞到
  armPoses    手臂姿勢庫：限位內的格點，逐一用 MuJoCo 檢查左右手都不碰撞後才留下
  moves       舞步（moves.py），附這支舞步在實測轉速下最快能跳到幾 BPM
"""
from __future__ import annotations

import argparse
import base64
import json
import math
from pathlib import Path

import mujoco
import numpy as np

from kebbi_model import ARM, BODY_GEOMS, HEAD, HEAD_GEOMS, REPO, SIDE, Kebbi
from moves import MOVES

HERE = Path(__file__).resolve().parent
OUT = HERE / "dist"           # 直接打包進 APK，只放 App 要用的檔案
DOCS = HERE.parent / "docs"

NAMES = {1: "頭上下", 2: "頭左右", 3: "右肩Z", 4: "右肩Y", 5: "右肩X", 6: "右肘",
         7: "左肩Z", 8: "左肩Y", 9: "左肩X", 10: "左肘"}
# 動作庫使用範圍：在實測限位內再退一點（實測值見 bench_summary.md）
HEAD_LIMITS = {1: (-12, 16), 2: (-29, 29)}   # 頭上仰超過 -12 時，頭後下方零件在模型裡會碰到底座
ARM_LIMITS = [(-75, 4), (-185, 25), (3, 77), (-80, 0)]
MOVING_DELAY_MS = 35          # 馬達轉動中再收到指令的延遲（鏡頭量測，motor_model.py）
MIN_CLEARANCE = 0.004         # 動作庫姿勢至少離其他零件 4 mm
GRID = ([-75, -50, -25, 0], list(range(-180, 21, 20)), [3, 22, 40, 58, 77], [-80, -60, -40, -20, 0])
SDF_CELL = 0.01


def motors() -> list[dict]:
    raw = json.loads((HERE / "data/motor_model.json").read_text(encoding="utf-8"))["motors"]
    limits = dict(HEAD_LIMITS)
    for ids in ARM.values():
        limits.update(dict(zip(ids, ARM_LIMITS)))
    out = []
    for m in range(1, 11):
        r = raw[str(m)]
        table = r["speed"]
        top = max(a for _, a in table)
        max_cmd = next(c for c, a in table if a >= top - 0.5)      # 再快也不會變快的那一格就停
        out.append({"id": m, "name": NAMES[m], "min": limits[m][0], "max": limits[m][1],
                    "delayMs": r["delayMs"], "movingDelayMs": MOVING_DELAY_MS, "tauMs": r["tauMs"],
                    "minCmd": 35 if r["stallBelow"] else 10, "maxCmd": max_cmd, "speed": table})
    return out


def kinematics(k: Kebbi) -> dict:
    """零位姿勢下每個關節的位置與轉軸（世界座標）。FK = 依序繞各軸旋轉（product of exponentials）。"""
    k.set_pose({})
    from build_urdf import MOTORS

    def joint(m: int) -> dict:
        j = k.model.joint(MOTORS[m][0]).id
        return {"motor": m, "sign": k.sign[m], "p": r6(k.data.xanchor[j]), "a": r6(k.data.xaxis[j])}

    def radius(geom_names, a, b) -> float:
        """膠囊半徑：包住零件 98% 頂點。"""
        v = np.vstack([k.verts_world(g) for g in geom_names])
        t = np.clip((v - a) @ (b - a) / ((b - a) @ (b - a)), 0, 1)[:, None]
        return float(np.quantile(np.linalg.norm(v - (a + t * (b - a)), axis=1), 0.98))

    arms = {}
    for s, ids in ARM.items():
        sh = k.data.xpos[k.model.body(f"{SIDE[s]}_shoulder_x").id].copy()
        el = k.data.xpos[k.model.body(f"{SIDE[s]}_elbow_y").id].copy()
        hand = k.data.xpos[k.model.body(f"{SIDE[s]}_end").id].copy()
        tip = el + (hand - el) * 0.55       # 膠囊端點往內縮，圓頭剛好到手的末端
        arms[s] = {"joints": [joint(m) for m in ids], "shoulder": r6(sh), "elbow": r6(el), "hand": r6(hand),
                   "tip": r6(tip),
                   "upperRadius": round(radius([f"{SIDE[s]}_upper_arm_link_mesh"], sh, el), 4),
                   "foreRadius": round(radius([f"{SIDE[s]}_lower_arm_link_mesh", f"led_{SIDE[s]}_hand_link_mesh"],
                                              el, tip), 4)}
    return {"arms": arms, "head": {"joints": [joint(m) for m in HEAD]}}


def r6(v) -> list[float]:
    return [round(float(x), 6) for x in v]


def sdf_grid(k: Kebbi, geoms) -> dict:
    """到零件（凸包）的距離場，單位 mm、int8；取自零位姿勢，頭的格子在執行時跟著頭轉。"""
    k.set_pose({})
    v = np.vstack([k.verts_world(g) for g in geoms])
    pad = 0.05
    lo = np.floor((v.min(0) - pad) / SDF_CELL) * SDF_CELL
    dims = np.ceil((v.max(0) + pad - lo) / SDF_CELL).astype(int) + 1
    axes = [lo[i] + np.arange(dims[i]) * SDF_CELL for i in range(3)]
    pts = np.stack(np.meshgrid(*axes, indexing="ij"), -1).reshape(-1, 3)

    # 用一顆 1 mm 的探針球量到每個零件的有號距離
    spec = mujoco.MjSpec()
    probe = spec.worldbody.add_body(name="probe", mocap=True)
    probe.add_geom(type=mujoco.mjtGeom.mjGEOM_SPHERE, size=[0.001, 0, 0])
    for n in geoms:
        gv = k.verts_world(n)
        spec.add_mesh(name=n, uservert=gv.ravel().tolist())     # 只給頂點 → MuJoCo 取凸包
        spec.worldbody.add_geom(type=mujoco.mjtGeom.mjGEOM_MESH, meshname=n)
    model = spec.compile()
    data = mujoco.MjData(model)
    pg = [g for g in range(model.ngeom) if model.geom_type[g] == mujoco.mjtGeom.mjGEOM_SPHERE][0]
    others = [g for g in range(model.ngeom) if g != pg]
    ft = np.zeros(6)
    out = np.empty(len(pts))
    mujoco.mj_kinematics(model, data)
    for i, p in enumerate(pts):
        data.geom_xpos[pg] = p
        out[i] = min(mujoco.mj_geomDistance(model, data, pg, g, 0.13, ft) for g in others) + 0.001
    mm = np.clip(np.round(out * 1000), -127, 127).astype(np.int8)
    return {"origin": r6(lo), "cell": SDF_CELL, "dims": dims.tolist(),
            "data": base64.b64encode(mm.tobytes()).decode()}


def direction(k: Kebbi, side: str) -> tuple[np.ndarray, np.ndarray]:
    p = lambda n: k.data.xpos[k.model.body(f"{SIDE[side]}_{n}").id]  # noqa: E731
    u, f = p("elbow_y") - p("shoulder_x"), p("end") - p("elbow_y")
    return u / np.linalg.norm(u), f / np.linalg.norm(f)


def tag(u: np.ndarray, elbow: float) -> str:
    """給人看的姿勢分類。u = 左臂上臂方向 (前, 外, 上)。"""
    if u[2] > 0.5:
        t = "上舉"
    elif u[2] < -0.75:
        t = "下垂"
    elif u[0] > abs(u[1]):
        t = "前舉"
    elif u[0] < -0.3:
        t = "後擺"
    else:
        t = "側舉"
    return t + ("・直臂" if elbow > -30 else "・彎肘")


def arm_poses(k: Kebbi) -> tuple[list[dict], dict]:
    kept, stats = [], {"grid": 0, "collision": 0, "duplicate": 0}
    descs: list[np.ndarray] = []
    for z in GRID[0]:
        for y in GRID[1]:
            for x in GRID[2]:
                for e in GRID[3]:
                    stats["grid"] += 1
                    k.set_pose({m: a for s in ARM for m, a in zip(ARM[s], (z, y, x, e))})
                    # 左右各自檢查；對側手臂的互撞由執行時的安全檢查處理（取決於兩手的組合）
                    if min(k.clearance(k.arm_pairs[s])[0] for s in ARM) < MIN_CLEARANCE:
                        stats["collision"] += 1
                        continue
                    u, f = direction(k, "L")
                    d = np.concatenate([u, f])
                    # 上臂和前臂方向都差不到 6° 的視為同一個姿勢，留關節轉動量較小的
                    dup = next((i for i, o in enumerate(descs)
                                if u @ o[:3] > 0.9945 and f @ o[3:] > 0.9945), None)
                    pose = {"j": [z, y, x, e], "tag": tag(u, e)}
                    effort = lambda j: abs(j[0]) + abs(j[1]) + abs(j[2])  # noqa: E731
                    if dup is None:
                        kept.append(pose)
                        descs.append(d)
                    else:
                        stats["duplicate"] += 1
                        if effort(pose["j"]) < effort(kept[dup]["j"]):
                            kept[dup], descs[dup] = pose, d
    return kept, stats


def actual_max(motor: dict) -> float:
    return max(a for _, a in motor["speed"])


def expand(mv: dict) -> list[dict]:
    """把定義轉成 JSON 格式；mirror 的舞步多產生一份左右對調的。"""
    def keys(swap: bool):
        out = []
        for beat, l, r, h in mv["keys"]:
            if swap:
                l, r, h = r, l, (h[0], -h[1])
            out.append({"beat": beat, "L": list(l), "R": list(r), "H": list(h)})
        return out

    base = {"zh": mv["zh"], "category": mv["category"], "energy": mv["energy"], "beats": mv["keys"][-1][0],
            "loop": mv["keys"][0][1:] == mv["keys"][-1][1:]}
    if mv["face"]:
        base["face"] = mv["face"]
    if not mv["mirror"]:
        return [{"id": mv["id"], **base, "keys": keys(False)}]
    return [{"id": mv["id"] + "_l", **base, "zh": mv["zh"] + "（左）", "keys": keys(False)},
            {"id": mv["id"] + "_r", **base, "zh": mv["zh"] + "（右）", "keys": keys(True)}]


def pose_of(key: dict) -> dict[int, float]:
    d = dict(zip(HEAD, key["H"]))
    for s in ARM:
        d.update(zip(ARM[s], key[s]))
    return d


def check_moves(k: Kebbi, mot: list[dict]) -> list[dict]:
    by_id = {m["id"]: m for m in mot}
    out = []
    for mv in (e for m in MOVES for e in expand(m)):
        max_bpm, slowest = 999.0, None
        worst, who = 1.0, None
        for a, b in zip(mv["keys"], mv["keys"][1:]):
            pa, pb = pose_of(a), pose_of(b)
            for m in pb:
                lim = by_id[m]
                if not lim["min"] <= pb[m] <= lim["max"] or not lim["min"] <= pa[m] <= lim["max"]:
                    raise ValueError(f"{mv['id']} 馬達 {m} 超出限位：{pa[m]} / {pb[m]}")
                need = abs(pb[m] - pa[m]) / actual_max(lim) + 0.05     # 50 ms 留給換向
                bpm = 60 * (b["beat"] - a["beat"]) / need
                if abs(pb[m] - pa[m]) > 1 and bpm < max_bpm:
                    max_bpm, slowest = bpm, m
            for f in np.linspace(0, 1, 11):                            # 沿路徑檢查碰撞
                k.set_pose({m: pa[m] + (pb[m] - pa[m]) * f for m in pb})
                if k.clearance(k.head_pairs)[0] < 0:                   # 頭和底座本來就靠很近，不重疊即可
                    raise ValueError(f"{mv['id']} 頭會碰到底座")
                d, pair = k.clearance(k.limb_pairs)
                if d < worst:
                    worst, who = d, pair
        if worst < MIN_CLEARANCE:
            raise ValueError(f"{mv['id']} 會碰撞：{who} 間隙 {worst * 1000:.1f} mm")
        mv["maxBpm"] = int(min(max_bpm, 240))
        mv["limitedBy"] = slowest
        mv["minClearanceMm"] = round(worst * 1000, 1)
        out.append(mv)
    return out


def write_tables(lib: dict, stats: dict) -> None:
    rows = ["# 動作庫內容（build_library.py 自動產生，請勿手改）", "",
            f"手臂姿勢 {len(lib['armPoses'])} 個（格點 {stats['grid']}，碰撞排除 {stats['collision']}，"
            f"重複合併 {stats['duplicate']}），左右手共用；舞步 {len(lib['moves'])} 支。", "",
            "## 舞步", "", "| id | 名稱 | 類別 | 能量 | 拍數 | 最快 BPM | 受限於 | 最小間隙 mm | 表情 |",
            "|---|---|---|---|---|---|---|---|---|"]
    for m in lib["moves"]:
        rows.append(f"| {m['id']} | {m['zh']} | {m['category']} | {m['energy']} | {m['beats']} | {m['maxBpm']} | "
                    f"{NAMES[m['limitedBy']]} | {m['minClearanceMm']}{'+' if m['minClearanceMm'] >= 20 else ''} | {m.get('face', '')} |")
    tags: dict[str, int] = {}
    for p in lib["armPoses"]:
        tags[p["tag"]] = tags.get(p["tag"], 0) + 1
    rows += ["", "## 手臂姿勢分布", "", "| 分類 | 數量 |", "|---|---|"]
    rows += [f"| {t} | {n} |" for t, n in sorted(tags.items())]
    rows += ["", "## 馬達", "", "| 馬達 | 動作庫範圍 ° | 起動延遲 ms | 最快實際轉速 °/s | 指令上限 °/s |", "|---|---|---|---|---|"]
    rows += [f"| M{m['id']} {m['name']} | {m['min']} ~ {m['max']} | {m['delayMs']} | {actual_max(m)} | {m['maxCmd']} |"
             for m in lib["motors"]]
    (DOCS / "motion-library-contents.md").write_text("\n".join(rows) + "\n", encoding="utf-8")


def write_image(k: Kebbi, lib: dict) -> None:
    import cv2
    k.model.vis.headlight.ambient[:] = 0.45
    ren = mujoco.Renderer(k.model, 200, 200)
    cam = mujoco.MjvCamera()
    cam.lookat, cam.distance, cam.azimuth, cam.elevation = [0, 0, 0.2], 0.72, 180, -5
    tiles = []
    for m in lib["moves"]:
        keys = m["keys"]
        for key in (keys[0], keys[len(keys) // 2]):
            k.set_pose(pose_of(key))
            mujoco.mj_forward(k.model, k.data)
            ren.update_scene(k.data, cam)
            im = ren.render()[:, :, ::-1].copy()
            cv2.putText(im, f"{m['id']} @{key['beat']}", (5, 14), cv2.FONT_HERSHEY_SIMPLEX, 0.42, (255, 255, 255), 1)
            tiles.append(im)
    cols = 10
    while len(tiles) % cols:
        tiles.append(np.zeros_like(tiles[0]))
    cv2.imwrite(str(DOCS / "moves.png"), np.vstack([np.hstack(tiles[i:i + cols]) for i in range(0, len(tiles), cols)]))
    ren.close()


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--no-image", action="store_true")
    a = ap.parse_args()
    OUT.mkdir(exist_ok=True)
    k = Kebbi()
    mot = motors()
    moves = check_moves(k, mot)
    poses, stats = arm_poses(k)
    lib = {"format": "kebbi-motion-library", "version": 1, "motors": mot, "kinematics": kinematics(k),
           "sdf": {"body": sdf_grid(k, BODY_GEOMS), "head": sdf_grid(k, HEAD_GEOMS)},
           "faces": {"neutral": "", "happy": "TTS_JoyA", "surprised": "TTS_Surprise", "angry": "TTS_AngerA",
                     "sad": "TTS_SadnessA"},
           "armPoses": poses, "moves": moves}
    path = OUT / "kebbi_motion_library.json"
    text = json.dumps(lib, ensure_ascii=False, separators=(",", ":"))
    text = text.replace('{"j":', '\n{"j":').replace('{"id":', '\n{"id":')     # 一筆一行，git diff 看得懂
    path.write_text(text + "\n", encoding="utf-8")
    write_tables(lib, stats)
    if not a.no_image:
        write_image(k, lib)
    print(f"{path}: {path.stat().st_size / 1024:.0f} KB, poses={len(poses)} {stats}, moves={len(moves)}")
    for m in moves:
        print(f"  {m['id']:14s} max {m['maxBpm']:3d} BPM (M{m['limitedBy']}) clearance {m['minClearanceMm']} mm")
    print({s: (v['upperRadius'], v['foreRadius']) for s, v in lib['kinematics']['arms'].items()},
          lib["sdf"]["body"]["dims"], lib["sdf"]["head"]["dims"])


if __name__ == "__main__":
    main()
