"""MuJoCo 版 Kebbi：給動作庫產生器與模擬播放器共用的薄包裝。

模型本身由 pc/sim/build_mjcf.py 從官方 3D 模型（pc/report/kebbi.glb）產生。
角度一律用「馬達角度」（度，和 ctlMotor 相同），右臂肩 X／肩 Z 的方向翻轉在這裡處理掉。
"""
from __future__ import annotations

import sys
from pathlib import Path

import mujoco
import numpy as np

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "pc" / "sim"))
from build_mjcf import build  # noqa: E402
from build_urdf import MOTORS  # noqa: E402

# 手臂關節順序在整個 solo 專案都是 [肩Z, 肩Y, 肩X, 肘]，頭是 [上下, 左右]
ARM = {"L": (7, 8, 9, 10), "R": (3, 4, 5, 6)}
HEAD = (1, 2)
SIDE = {"L": "left", "R": "right"}

BODY_GEOMS = ("footprint_link_mesh", "footprint2_link_mesh", "footprint3_link_mesh", "led_chest_link_mesh")
HEAD_GEOMS = ("head1_link_mesh", "head2_link_mesh", "head3_link_mesh", "led_head_link_mesh")


def arm_geoms(side: str) -> tuple[str, ...]:
    s = SIDE[side]
    return (f"{s}_upper_arm_link_mesh", f"{s}_lower_arm_link_mesh", f"led_{s}_hand_link_mesh")


class Kebbi:
    def __init__(self) -> None:
        self.model = mujoco.MjModel.from_xml_path(str(build()))
        self.data = mujoco.MjData(self.model)
        self.qadr = {m: self.model.jnt_qposadr[self.model.joint(MOTORS[m][0]).id] for m in MOTORS}
        self.act = {m: self.model.actuator(f"m{m}_{MOTORS[m][0]}").id for m in MOTORS}
        self.sign = {m: MOTORS[m][3] for m in MOTORS}
        self._fromto = np.zeros(6)
        g = lambda n: self.model.geom(n).id  # noqa: E731
        moving = {s: [g(n) for n in arm_geoms(s)] for s in ARM}
        fixed = [g(n) for n in BODY_GEOMS]
        head = [g(n) for n in HEAD_GEOMS]
        pairs = []
        for s in ARM:
            pairs += [(a, b) for a in moving[s] for b in fixed + head]
        pairs += [(a, b) for a in moving["L"] for b in moving["R"]]
        # 頭 × 身體（head4 是插在身體裡的頸部，不列入）
        pairs += [(h, b) for h in head for b in fixed]
        self.set_pose({})
        rest = {p: self.distance(*p) for p in pairs}
        # 站姿就貼著的零件對（肩膀旁的上臂）不算碰撞
        self.pairs = [p for p in pairs if rest[p] > 0.0]
        self.head_pairs = [p for p in self.pairs if p[0] in head]
        self.limb_pairs = [p for p in self.pairs if p[0] not in head]
        self.arm_pairs = {s: [p for p in self.pairs if p[0] in moving[s] and p[1] in fixed + head] for s in ARM}

    def set_pose(self, deg: dict[int, float]) -> None:
        self.data.qpos[:] = 0
        for m, a in deg.items():
            self.data.qpos[self.qadr[m]] = np.radians(a) * self.sign[m]
        mujoco.mj_kinematics(self.model, self.data)

    def distance(self, a: int, b: int, cap: float = 0.02) -> float:
        return mujoco.mj_geomDistance(self.model, self.data, a, b, cap, self._fromto)

    def clearance(self, pairs=None) -> tuple[float, tuple[str, str] | None]:
        """目前姿勢的最小間隙（公尺，負值＝穿透）與是哪一對零件；超過 2 cm 回報 0.02。"""
        best, who = 0.02, None
        for a, b in pairs if pairs is not None else self.pairs:
            d = self.distance(a, b)
            if d < best:
                best, who = d, (self.model.geom(a).name, self.model.geom(b).name)
        return best, who

    def verts_world(self, geom: str) -> np.ndarray:
        g = self.model.geom(geom).id
        me = self.model.geom_dataid[g]
        lo = self.model.mesh_vertadr[me]
        v = self.model.mesh_vert[lo: lo + self.model.mesh_vertnum[me]]
        return v @ self.data.geom_xmat[g].reshape(3, 3).T + self.data.geom_xpos[g]

    def degrees(self) -> dict[int, float]:
        return {m: float(np.degrees(self.data.qpos[a]) * self.sign[m]) for m, a in self.qadr.items()}
