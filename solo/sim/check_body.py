"""對照 App 的簡化幾何（膠囊 + 距離場）與 MuJoCo 的 3D 網格：App 說安全的姿勢，網格真的不能碰撞。

    python solo/sim/check_body.py --java "java -cp <classes>:<json.jar>"
"""
import argparse
import json
import subprocess
import sys
import tempfile
from pathlib import Path

import numpy as np

SOLO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SOLO / "library"))
from kebbi_model import Kebbi  # noqa: E402

LIB = SOLO / "library/dist/kebbi_motion_library.json"
MARGIN = 0.004                 # 同 Safety.MARGIN


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--java", required=True, help="java 指令與 classpath")
    ap.add_argument("-n", type=int, default=6000)
    a = ap.parse_args()
    motors = json.loads(LIB.read_text(encoding="utf-8"))["motors"]
    lo, hi = (np.array([m[k] for m in motors]) for k in ("min", "max"))
    rng = np.random.default_rng(0)
    q = rng.uniform(lo, hi, (a.n, 10))
    # 一半集中在雙手胸前往內收：最容易撞的區域
    n = a.n // 2
    for z, y, x in ((2, 3, 4), (6, 7, 8)):
        q[:n, z], q[:n, y], q[:n, x] = rng.uniform(-75, -45, n), rng.uniform(-120, -30, n), rng.uniform(3, 20, n)
    with tempfile.TemporaryDirectory() as tmp:
        src, dst = Path(tmp) / "q.json", Path(tmp) / "fk.json"
        src.write_text(json.dumps(q.tolist()))
        subprocess.run([*a.java.split(), "com.taiwanet.kebbi.solo.cli.SoloCli", "fk", str(LIB), str(src), str(dst)],
                       check=True, stderr=subprocess.DEVNULL)
        java = np.array(json.loads(dst.read_text()))
    k = Kebbi()
    pos_err, mesh = 0.0, np.empty(a.n)
    for i, row in enumerate(q):
        k.set_pose(dict(zip(range(1, 11), row)))
        mesh[i] = k.clearance(k.limb_pairs)[0]
        want = np.concatenate([k.data.xpos[k.model.body(b).id] for b in
                               ("left_elbow_y", "left_end", "right_elbow_y", "right_end")])
        pos_err = max(pos_err, np.abs(java[i, 1:] - want).max())
    safe = java[:, 0] >= MARGIN
    missed = safe & (mesh <= 0)
    alarm = ~safe & (mesh > MARGIN)
    print(f"姿勢 {a.n}：正向運動學最大誤差 {pos_err * 1000:.3f} mm；網格碰撞 {(mesh <= 0).sum()} 個，漏判 {missed.sum()} 個；"
          f"判為安全的最小網格間隙 {mesh[safe].min() * 1000:.1f} mm；多擋 {alarm.sum()} 個（{alarm.mean():.1%}）")
    return 1 if missed.any() or pos_err > 1e-4 else 0


if __name__ == "__main__":
    sys.exit(main())
