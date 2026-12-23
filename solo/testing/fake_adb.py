#!/usr/bin/env python3
"""假的 adb，給 test_kebbi_test.py 用：檔案操作在暫存資料夾真的執行，App 則回傳固定的結果。

App 的規則：每張照片與鏡頭看到的都是 happy；檔名 0001.jpg 看不到臉；只有名稱 REAL 的動畫會讓臉改變。
換臉時把名稱寫進 FAKE_ROOT/face，FakeWebcam 依檔案的修改時間決定臉什麼時候「看得到」。
"""
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(os.environ["FAKE_ROOT"])
STUBS = f"""
am() {{ "{sys.executable}" "{__file__}" app "$@"; }}
screencap() {{ "{sys.executable}" "{__file__}" screencap; }}
pm() {{ echo package:com.taiwanet.kebbisolo; }}
pidof() {{ [ ! -f "{ROOT}/crashed" ] && echo 123; }}
logcat() {{ echo "FATAL EXCEPTION: main"; }}
"""


def local(path):
    return path.replace("/sdcard", str(ROOT))


def uptime():
    return round(float(Path("/proc/uptime").read_text().split()[0]) * 1000)


def app(args):
    extras = {args[i + 1]: args[i + 2] for i, a in enumerate(args) if a in ("--es", "--ei", "--ez")}
    if extras["mode"] == "stop":
        return
    if extras["case"] == "bench":       # 拿來測當掉的情況
        (ROOT / "crashed").touch()
        return
    subprocess.Popen([sys.executable, __file__, "work", json.dumps(extras)], stdin=subprocess.DEVNULL,
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def work(x):
    folder = Path(local("/sdcard/Android/data/com.taiwanet.kebbisolo/files/tests")) / x["id"]
    k = [[100 + 10 * i, 50, 0.9] for i in range(17)]
    report = {"engine": "fake", "memoryMb": 300, "cpuCores": 2.5}
    with open(folder / "events.jsonl", "w", encoding="utf-8") as out:
        def event(kind, **o):
            out.write(json.dumps({**o, "type": kind, "t": uptime()}) + "\n")
            out.flush()

        if x["case"] == "images":
            for f in sorted((folder / "in").iterdir()):
                event("image", file=f.name, k=k, poseMs=30.0, faceMs=20.0, **({} if f.name == "0001.jpg" else {"label": "happy", "s": [0, 1, 0, 0, 0]}))
        elif x["case"] == "camera":
            end = time.time() + int(x["seconds"])
            while time.time() < end:
                taken = uptime()
                time.sleep(0.1)
                event("pose", taken=taken, k=k)
                event("face", taken=taken, label="happy", stable="happy")
            report.update(fps=10.0, faceFps=10.0)
        elif x["case"] == "faces":
            for name in x["names"].split(","):
                o = {"name": name, "api": "playFaceAnimation"}
                event("face_neutral", **o)
                time.sleep(2.5)
                (ROOT / "face").write_text(name)
                event("face_start", **o)
                time.sleep(3)
                event("face_end", **o)
                (ROOT / "face").write_text("")
        elif x["case"] == "nuwa":
            event("nuwa", module="faceDetection", processMs=40, data='[{"left":1}]')
            report = {"error": "java.io.IOException: 連不上女媧相機服務"}
    (folder / "report.json").write_text(json.dumps(report), encoding="utf-8")


def screencap():
    face = ROOT / "face"
    changed = face.exists() and face.read_text() == "REAL"
    sys.stdout.buffer.write((ROOT / ("changed.png" if changed else "normal.png")).read_bytes())


def main(args):
    if args[0] == "-s":
        args = args[2:]
    command, rest = args[0], args[1:]
    if command == "devices":
        print("List of devices attached\nFAKE\tdevice\n")
    elif command in ("shell", "exec-out"):
        sys.exit(subprocess.run(["bash", "-c", STUBS + local(rest[0])]).returncode)
    elif command == "push":
        shutil.copy(rest[0], local(rest[1]))
    elif command == "pull":
        shutil.copy(local(rest[0]), rest[1])
    elif command == "app":
        app(rest)
    elif command == "work":
        work(json.loads(rest[0]))
    elif command == "screencap":
        screencap()
    else:
        sys.exit(f"沒有實作：{command}")


if __name__ == "__main__":
    main(sys.argv[1:])
