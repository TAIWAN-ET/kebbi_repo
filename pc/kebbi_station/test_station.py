"""測試站本身的測試，不需要 Kebbi、網路：python3 -m unittest discover pc/kebbi_station"""
import json
import struct
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))

import station  # noqa: E402
from avi import MjpegAvi  # noqa: E402

SHA = "b67a1920d13616b8e350adc76bea469847fa1dba"


class Release(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        patch = mock.patch.object(station, "CACHE", Path(temp.name))
        patch.start()
        self.addCleanup(patch.stop)
        self.downloads = []

    def fake(self, info):
        def release_build(tag):
            self.tag = tag
            return info, {"kebbi.apk": "https://x/kebbi.apk", "kebbi-solo.apk": "https://x/kebbi-solo.apk"}

        def download(url, dest, auth=False):
            self.downloads.append(url)
            return dest
        return (mock.patch.object(station, "release_build", release_build),
                mock.patch.object(station, "download", download),
                mock.patch.object(station, "head_sha", lambda branch: SHA))

    def test_tags_follow_build_apk_yml(self):
        self.assertEqual(station.release_tag("master"), "kebbi-latest")
        self.assertEqual(station.release_tag("claude/project-thread-k5igva"), "kebbi-br-project-thread-k5igva")
        self.assertEqual(station.release_tag("claude/build-apk-a/b"), "kebbi-br-build-apk-a-b")
        self.assertIsNone(station.release_tag("claude/kebbi-test-station"))

    def test_solo_apk_comes_from_the_branch_release(self):
        a, b, c = self.fake({"commit": SHA, "built_at": "now"})
        with a, b, c:
            dest = station.get_apk("claude/project-thread-k5igva", "release", "solo")
        self.assertEqual(self.tag, "kebbi-br-project-thread-k5igva")
        self.assertEqual(self.downloads, ["https://x/kebbi-solo.apk"])
        self.assertTrue(dest.name.endswith("-b67a192-solo.apk"))

    def test_other_commit_is_not_used(self):
        for info in ({"commit": "0" * 40}, {}):      # 別的 commit 編的，或舊的 release 沒有 build-info.txt
            a, b, c = self.fake(info)
            with a, b, c, self.assertRaises(SystemExit) as e:
                station.get_apk("master", "release", "solo")
            self.assertEqual(self.downloads, [])
            self.assertIn("kebbi-latest", str(e.exception))

    def test_last_deploy_decides_the_default_app(self):
        self.assertEqual(station.pkg_of("solo"), "com.taiwanet.kebbisolo")
        self.assertEqual(station.pkg_of(None), "com.taiwanet.kebbilink")
        (station.CACHE / "last_deploy.json").write_text(json.dumps({"pkg": "com.taiwanet.kebbisolo"}))
        self.assertEqual(station.pkg_of(None), "com.taiwanet.kebbisolo")
        self.assertEqual(station.pkg_of("com.example"), "com.example")

    def test_package_is_guessed_from_the_file_name_without_aapt(self):
        with mock.patch.object(station.shutil, "which", lambda name: None):
            self.assertEqual(station.apk_package(Path("/nope/kebbi-solo.apk")), "com.taiwanet.kebbisolo")
            self.assertEqual(station.apk_package(Path("/nope/kebbi.apk")), "com.taiwanet.kebbilink")


class Avi(unittest.TestCase):
    def test_header_and_index(self):
        frames = [b"\xff\xd8" + bytes([i]) * (100 + i) + b"\xff\xd9" for i in range(5)]
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "a.avi"
            with MjpegAvi(path, 640, 480) as avi:
                for f in frames:
                    avi.add(f)
                avi.fps = 25
            data = path.read_bytes()
        self.assertEqual((data[:4], data[8:12]), (b"RIFF", b"AVI "))
        self.assertEqual(struct.unpack_from("<I", data, 4)[0], len(data) - 8)
        avih = data.index(b"avih") + 8
        self.assertEqual(struct.unpack_from("<I", data, avih)[0], 40000)          # 1/25 秒
        self.assertEqual(struct.unpack_from("<I", data, avih + 16)[0], 5)         # 幀數
        movi = data.index(b"movi")
        idx = data.index(b"idx1") + 8
        for i, f in enumerate(frames):
            _, _, offset, size = struct.unpack_from("<4s3I", data, idx + 16 * i)
            self.assertEqual(data[movi + offset + 8:movi + offset + 8 + size], f)


if __name__ == "__main__":
    unittest.main()
