"""MuJoCo 模擬的測試：由 pc/report/kebbi.glb 建模型、播放一步指令，確認關節、限位和實機馬達模型都有套上。

    python -m pytest pc/tests/test_mujoco_sim.py      # 沒裝 mujoco 會自動略過
"""

from __future__ import annotations

import json
import math
import sys
from pathlib import Path

import pytest

mujoco = pytest.importorskip("mujoco")
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "sim"))
import build_mjcf  # noqa: E402
import motor_model  # noqa: E402
import mujoco_sim  # noqa: E402
from build_urdf import MOTORS, REAL_LIMITS  # noqa: E402


def test_model_has_ten_motors_with_real_limits(tmp_path):
    model = mujoco.MjModel.from_xml_path(str(build_mjcf.build(tmp_path)))
    assert model.nu == 10
    for mid, (jn, lo, hi, sign, _) in MOTORS.items():
        j = mujoco.mj_name2id(model, mujoco.mjtObj.mjOBJ_JOINT, jn)
        assert j >= 0, jn
        lo, hi = REAL_LIMITS.get(mid, (lo, hi))
        want = sorted((math.radians(lo) * sign, math.radians(hi) * sign))
        assert model.jnt_range[j] == pytest.approx(want, abs=1e-5)


def test_step_follows_measured_delay_and_speed(tmp_path):
    script = {"name": "step", "durationMs": 1500, "steps": [
        {"t": 0, "cmds": [{"motor": 4, "deg": 0, "speed": 60}]},
        {"t": 300, "cmds": [{"motor": 4, "deg": -90, "speed": 200}]},
    ]}
    path = tmp_path / "s.json"
    path.write_text(json.dumps(script))
    r = mujoco_sim.run(path, False, tmp_path / "r.json")
    mm = motor_model.load()
    start = 0.3 + motor_model.delay_s(mm, 4)
    speed = motor_model.actual_speed(mm, 4, 200)
    by_t = {f["t"] / 1000: f["actual"]["4"] for f in r["frames"]}
    before = [a for t, a in by_t.items() if t < start - 0.02]
    assert max(abs(a) for a in before) < 1.0                     # 延遲內不動
    mid = min(by_t, key=lambda t: abs(t - (start + 0.25)))
    assert abs(by_t[mid]) == pytest.approx(speed * (mid - start), abs=8)   # 以實測轉速前進
    assert by_t[max(by_t)] == pytest.approx(-90, abs=1.5)        # 最後到位
    assert r["new_collisions"] == []
