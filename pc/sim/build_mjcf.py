"""從 repo 內的官方 3D 模型 pc/report/kebbi.glb 產生 MuJoCo 模型（MJCF）。

和 build_urdf.py 用同一套馬達定義（MOTORS / REAL_LIMITS / HW_MAX_VEL / 顏色），但來源是 repo 裡就有的 kebbi.glb，
不需要 repo 外的 kebbi_3d_model/ 資料夾：
- glb 的節點樹就是 robot.xml 的關節樹：有 extras.axis 的節點是關節（原點 = 節點的 translation/rotation），
  名字在 MOTORS 裡的做成 hinge（套實機到得了的範圍，右臂 shoulder_x / shoulder_z 依 MOTOR_SIGN 翻轉），其餘固定
- 網格（公尺、Z 朝上）匯出成 binary STL 給 MuJoCo 載入
- 每顆馬達一個 position 致動器，力矩上限 TORQUE_LIMIT（估計值，和 PyBullet 版相同）
- 質量照 URDF：有網格的零件 0.05 kg、慣量 1e-4，其餘節點 1 g（官方沒公開，估計值）
- 零件之間不產生接觸力（contype=0），自碰撞由 mujoco_sim.py 另外用 mj_geomDistance 偵測，和 PyBullet 版一致

用法：python build_mjcf.py   （輸出到 pc/sim/build/mjcf/kebbi.xml）
"""

from __future__ import annotations

import json
import math
import struct
from pathlib import Path

import numpy as np

from build_urdf import BODY_COLOR, HW_MAX_VEL, JOINT_COLORS, JOINT_TO_MOTOR, MOTORS, REAL_LIMITS, color_key

HERE = Path(__file__).resolve().parent
GLB = HERE.parent / "report" / "kebbi.glb"
OUT_DIR = HERE / "build" / "mjcf"

TORQUE_LIMIT = 5.0      # N·m，估計值（同 pybullet_sim.py）
KP = 20.0               # position 致動器增益（N·m/rad）；馬達模型的速度/延遲由 mujoco_sim.py 的設定點處理
LINK_MASS = 0.05        # kg，估計值（同 build_urdf.py）
JOINT_DAMPING = 0.02    # N·m·s/rad，讓輕零件在 1/240 s 步長下穩定
ARMATURE = 1e-4         # 馬達轉子等效慣量（估計值），同樣是為了數值穩定


def read_glb(path: Path):
    data = path.read_bytes()
    jlen = struct.unpack_from("<I", data, 12)[0]
    gltf = json.loads(data[20:20 + jlen])
    off = 20 + jlen
    blen = struct.unpack_from("<I", data, off)[0]
    binary = data[off + 8: off + 8 + blen]
    return gltf, binary


def accessor(gltf, binary, idx) -> np.ndarray:
    a = gltf["accessors"][idx]
    bv = gltf["bufferViews"][a["bufferView"]]
    dtype = {5126: np.float32, 5125: np.uint32, 5123: np.uint16, 5121: np.uint8}[a["componentType"]]
    ncomp = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4}[a["type"]]
    start = bv.get("byteOffset", 0) + a.get("byteOffset", 0)
    arr = np.frombuffer(binary, dtype=dtype, count=a["count"] * ncomp, offset=start)
    return arr.reshape(-1, ncomp) if ncomp > 1 else arr


def write_stl(path: Path, verts: np.ndarray, faces: np.ndarray) -> None:
    tris = verts[faces].reshape(-1, 9).astype(np.float32)
    rec = np.zeros(len(tris), dtype=[("n", "<f4", 3), ("v", "<f4", 9), ("a", "<u2")])
    rec["v"] = tris
    with open(path, "wb") as f:
        f.write(b"kebbi".ljust(80, b"\0"))
        f.write(struct.pack("<I", len(tris)))
        f.write(rec.tobytes())


def fmt(v) -> str:
    return " ".join(f"{x:.6g}" for x in v)


def build(out_dir: Path = OUT_DIR, glb: Path = GLB) -> Path:
    gltf, binary = read_glb(glb)
    nodes = gltf["nodes"]
    mesh_dir = out_dir / "meshes"
    mesh_dir.mkdir(parents=True, exist_ok=True)

    assets, used_meshes = [], set()
    parent_of = {c: i for i, n in enumerate(nodes) for c in n.get("children", [])}

    def driver(idx: int) -> str | None:
        """帶動這個零件的最近一顆馬達的顏色 key。"""
        while idx in parent_of:
            name = nodes[idx].get("name", "")
            if name in JOINT_TO_MOTOR:
                return color_key(name)
            idx = parent_of[idx]
        return None

    def export_mesh(mi: int) -> str:
        name = gltf["meshes"][mi]["name"]
        if mi not in used_meshes:
            used_meshes.add(mi)
            prim = gltf["meshes"][mi]["primitives"][0]
            verts = accessor(gltf, binary, prim["attributes"]["POSITION"])
            faces = accessor(gltf, binary, prim["indices"]).reshape(-1, 3)
            write_stl(mesh_dir / f"{name}.stl", verts, faces)
            assets.append(f'    <mesh name="{name}" file="meshes/{name}.stl"/>')
        return name

    def pose_attrs(n: dict) -> str:
        s = ""
        if "translation" in n:
            s += f' pos="{fmt(n["translation"])}"'
        if "rotation" in n:
            x, y, z, w = n["rotation"]
            s += f' quat="{fmt((w, x, y, z))}"'
        return s

    lines: list[str] = []
    actuators: list[str] = []

    def emit(idx: int, depth: int) -> None:
        n = nodes[idx]
        name = n.get("name", f"node{idx}")
        pad = "  " * depth
        children = n.get("children", [])
        if "mesh" in n:                                    # 網格葉節點 → geom
            mname = export_mesh(n["mesh"])
            key = driver(idx)
            r, g, b = JOINT_COLORS[key] if key else BODY_COLOR
            lines.append(f'{pad}<geom name="{name}" type="mesh" mesh="{mname}"{pose_attrs(n)} '
                         f'rgba="{r} {g} {b} 1" class="part"/>')
            return
        if not children:                                   # 感測器等標記點 → site
            lines.append(f'{pad}<site name="{name}"{pose_attrs(n)} size="0.004" rgba="1 0 0 0.5" group="3"/>')
            return
        lines.append(f'{pad}<body name="{name}"{pose_attrs(n)}>')
        has_mesh = any("mesh" in nodes[c] for c in children)
        mass, inertia = (LINK_MASS, "1e-4") if has_mesh else (0.001, "1e-6")   # 同 URDF：無網格的節點 1 g
        lines.append(f'{pad}  <inertial pos="0 0 0" mass="{mass}" diaginertia="{inertia} {inertia} {inertia}"/>')
        mid = JOINT_TO_MOTOR.get(name)
        if mid is not None:
            axis = n["extras"]["axis"]
            _, lo, hi, sign, _ = MOTORS[mid]
            lo, hi = REAL_LIMITS.get(mid, (lo, hi))
            rlo, rhi = (lo, hi) if sign == 1 else (-hi, -lo)
            lines.append(f'{pad}  <joint name="{name}" type="hinge" axis="{fmt(axis)}" limited="true" '
                         f'range="{math.radians(rlo):.6f} {math.radians(rhi):.6f}"/>')
            actuators.append(f'    <position name="m{mid}_{name}" joint="{name}" kp="{KP}" dampratio="1" '
                             f'forcelimited="true" forcerange="{-TORQUE_LIMIT} {TORQUE_LIMIT}"/>')
        for c in children:
            emit(c, depth + 1)
        lines.append(f"{pad}</body>")

    root = next(i for i, n in enumerate(nodes) if n.get("name") == "base_link")
    emit(root, 2)

    # 致動器依馬達編號排序：data.ctrl[i] 對應 MOTORS 第 i+1 顆
    actuators.sort(key=lambda s: int(s.split('name="m')[1].split("_")[0]))
    max_vel = {MOTORS[m][0]: math.radians(v) for m, v in HW_MAX_VEL.items()}
    xml = f"""<mujoco model="kebbi">
  <!-- 由 build_mjcf.py 從 pc/report/kebbi.glb 產生，請勿手改 -->
  <compiler angle="radian" meshdir="." autolimits="true" inertiafromgeom="false"/>
  <option timestep="{1 / 240:.6f}" gravity="0 0 -9.8" integrator="implicitfast"/>
  <custom>
    <!-- 硬體最快轉速 rad/s（build_urdf.HW_MAX_VEL） -->
{chr(10).join(f'    <numeric name="maxvel_{k}" data="{v:.6f}"/>' for k, v in max_vel.items())}
  </custom>
  <default>
    <mesh inertia="shell"/>
    <joint damping="{JOINT_DAMPING}" armature="{ARMATURE}"/>
    <default class="part">
      <geom contype="0" conaffinity="0" group="1"/>
    </default>
  </default>
  <visual>
    <global offwidth="1280" offheight="960"/>
  </visual>
  <asset>
    <texture name="grid" type="2d" builtin="checker" rgb1=".92 .93 .95" rgb2=".85 .87 .9" width="300" height="300"/>
    <material name="grid" texture="grid" texrepeat="8 8"/>
{chr(10).join(assets)}
  </asset>
  <worldbody>
    <light pos="0.4 -0.4 0.8" dir="-0.5 0.5 -1" diffuse="0.8 0.8 0.8"/>
    <light pos="-0.4 0.4 0.8" dir="0.5 -0.5 -1" diffuse="0.4 0.4 0.4"/>
    <geom name="floor" type="plane" size="0.5 0.5 0.01" material="grid" contype="0" conaffinity="0"/>
    <camera name="front" pos="0.75 -0.25 0.35" xyaxes="0.316 0.949 0 -0.2 0.067 0.977"/>
{chr(10).join(lines)}
  </worldbody>
  <actuator>
{chr(10).join(actuators)}
  </actuator>
</mujoco>
"""
    out = out_dir / "kebbi.xml"
    out.write_text(xml, encoding="utf-8")
    return out


if __name__ == "__main__":
    path = build()
    try:
        import mujoco
        m = mujoco.MjModel.from_xml_path(str(path))
        print(f"wrote {path}  (bodies={m.nbody}, hinges={m.njnt}, actuators={m.nu}, meshes={m.nmesh})")
    except ImportError:
        print("wrote", path, "（未安裝 mujoco，沒有驗證載入）")
