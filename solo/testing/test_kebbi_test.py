"""測試工具本身的測試，不需要 Kebbi 也不需要模型：python -m unittest discover solo/testing（需要 Linux）"""
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import cv2
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import images
import kebbi_test
import metrics
from devices import Adb


class Metrics(unittest.TestCase):
    def test_missed_face_counts_as_wrong(self):
        m, confusion = metrics.classify([("happy", "happy"), ("happy", None), ("sad", "happy"), (None, "sad")])
        self.assertEqual(m["accuracy"], 0.333)
        self.assertEqual(m["recall.happy"], 0.5)
        self.assertEqual(m["precision.happy"], 0.5)
        self.assertEqual(m["balancedAccuracy"], 0.25)
        self.assertEqual(confusion["happy"], {"happy": 1, "None": 1})

    def test_reaction_is_measured_from_the_picture_change(self):
        photo = images.Photo("a.jpg", "happy", Path("a.jpg"))
        face = [{"type": "face", "taken": t, "t": t + 100, "label": "happy" if t >= 1000 else "neutral",
                 "stable": "happy" if t >= 1400 else "neutral"} for t in range(0, 3000, 200)]
        m, _ = metrics.screen(face, {}, [(photo, 1000, 3000)])
        self.assertEqual(m["reactionMs"], 500)
        self.assertEqual(m["accuracy"], 1)
        self.assertEqual(m["stableAccuracy"], 1)

    def test_limits_need_a_value(self):
        checks = kebbi_test.check({"a": 0.9, "b": 50}, {"a": [0.8, None], "b": [None, 40], "missing": [0, 1]})
        self.assertEqual([c["ok"] for c in checks], [True, False, False])


class WithFakeAdb(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.device = self.root / "device"
        self.device.mkdir()
        for name, level in ("normal", 50), ("changed", 200):
            png = cv2.imencode(".png", np.full((450, 800, 3), level, np.uint8))[1]
            (self.device / f"{name}.png").write_bytes(png)
        env = mock.patch.dict(os.environ, {"ADB": str(HERE / "fake_adb.py"), "FAKE_ROOT": str(self.device)})
        env.start()
        self.addCleanup(env.stop)
        self.photos = self.root / "照片"
        for label, n in (("happy", 2), ("sad", 1), ("none", 1)):
            (self.photos / label).mkdir(parents=True)
            for i in range(n):
                data = cv2.imencode(".jpg", np.full((90, 160, 3), 99, np.uint8))[1]
                (self.photos / label / f"圖 {i}.jpg").write_bytes(data)
        self.tester = kebbi_test.Tester(Adb(), self.root / "out")

    def left_on_device(self):
        return [p for p in self.device.rglob("*") if p.is_file() and "tests" in p.parts]

    def test_images(self):
        r = self.tester.run("a", "images", input=str(self.photos), limits={"accuracy": [0.9, None]})
        self.assertNotIn("error", r)
        self.assertEqual(r["metrics"]["images"], 4)
        self.assertEqual(r["metrics"]["accuracy"], 0.333)       # 0001 看不到臉、sad 被當成 happy
        self.assertEqual(r["metrics"]["falseFace"], 1)
        self.assertFalse(r["limits"][0]["ok"])
        self.assertEqual(self.left_on_device(), [])             # 照片不留在機器人上
        self.assertFalse((self.root / "out/a/in").exists())

    def test_screen_lines_up_both_clocks(self):
        with mock.patch.object(images, "Screen", lambda window, real=images.Screen: real(False)):
            r = self.tester.run("a", "screen", input=str(self.photos), dwell=1.0, gap=0.2)
        self.assertNotIn("error", r)
        self.assertEqual(r["metrics"]["images"], 3)
        self.assertEqual(r["metrics"]["accuracy"], 0.667)

    def test_faces_tells_missing_animations_apart(self):
        r = self.tester.run("a", "faces", names="REAL,MISSING")
        self.assertEqual({x["name"]: x["visible"] for x in r["details"]["animations"]}, {"REAL": True, "MISSING": False})

    def test_failures_are_reported(self):
        failed = self.tester.run("a", "nuwa", seconds=1)
        self.assertIn("連不上", failed["error"])
        with mock.patch("time.sleep"), mock.patch("time.monotonic", side_effect=iter(range(0, 9999, 2)).__next__):
            crashed = self.tester.run("b", "bench")
        self.assertIn("當掉", crashed["error"])
        self.assertIn("FATAL", (self.root / "out/b/crash.txt").read_text())
        text = kebbi_test.report.markdown([failed, crashed])
        self.assertEqual(text.count("失敗："), 4)


class Suite(unittest.TestCase):
    def test_example_is_valid(self):
        for c in kebbi_test.load_suite(HERE / "suite.example.json"):
            self.assertTrue(hasattr(kebbi_test.Tester, c["case"]))
            self.assertLessEqual(set(c.get("limits", {})) - {"recall.happy"}, set(kebbi_test.report.NAMES))

    def test_typo_is_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "s.json"
            p.write_text(json.dumps({"cases": [{"name": "a", "case": "camera", "second": 3}]}))
            with self.assertRaises(SystemExit):
                kebbi_test.load_suite(p)


if __name__ == "__main__":
    unittest.main()
