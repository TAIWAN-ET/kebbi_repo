"""跑測試的地方：Kebbi（用 adb）或這台電腦。兩者的輸入輸出格式相同，後面的統計不用分辨。

資料夾格式見 app 的 TestRun.java：in/ 是輸入，events.jsonl 邊跑邊寫，report.json 出現就代表結束。
"""
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "solo/tools"))

os.environ.setdefault("GLOG_minloglevel", "2")     # MediaPipe 在電腦上的一般訊息太多

PACKAGE = "com.taiwanet.kebbisolo"
ACTIVITY = PACKAGE + "/com.taiwanet.kebbi.solo.app.MainActivity"
ROOT = f"/sdcard/Android/data/{PACKAGE}/files/tests"


class DeviceError(RuntimeError):
    """連線或裝置的問題，不是測試結果不好。"""


class Adb:
    name = "Kebbi"

    def __init__(self, serial=None):
        self.adb = os.environ.get("ADB") or shutil.which("adb")
        if not self.adb:
            raise DeviceError("找不到 adb，請先安裝 Android platform-tools，或用環境變數 ADB 指定位置")
        self.serial = []
        lines = self.run("devices").splitlines()[1:]
        ready = [x.split()[0] for x in lines if re.search(r"\sdevice$", x.strip())]
        if serial and serial not in ready or not ready:
            raise DeviceError(f"adb 沒有連到 {serial or '任何裝置'}（adb devices：{'、'.join(filter(None, lines)) or '空的'}）")
        if not serial and len(ready) > 1:
            raise DeviceError(f"連了不只一台，請用 --serial 指定：{'、'.join(ready)}")
        self.serial = ["-s", serial or ready[0]]
        if PACKAGE not in self.shell(f"pm list packages {PACKAGE}"):
            raise DeviceError("Kebbi 上還沒有安裝 kebbi-solo.apk")
        self.shell(f"pm grant {PACKAGE} android.permission.CAMERA")

    def run(self, *args, timeout=60, binary=False):
        try:
            p = subprocess.run([self.adb, *self.serial, *args], capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise DeviceError(f"adb {args[0]} 超過 {timeout} 秒沒有回應")
        if p.returncode:
            raise DeviceError(f"adb {args[0]} 失敗：{(p.stderr or p.stdout).decode(errors='replace').strip()}")
        return p.stdout if binary else p.stdout.decode("utf-8", "replace")

    def shell(self, command, **kw):
        return self.run("shell", command, **kw)

    def clock(self):
        """Kebbi 開機後毫秒數 − 這台電腦的時鐘。來回最快的那次最準。"""
        best = None
        for _ in range(8):
            a = now()
            uptime = float(self.shell("cat /proc/uptime").split()[0]) * 1000
            b = now()
            if best is None or b - a < best[0]:
                best = (b - a, uptime - (a + b) / 2)
        return best[1]

    def start(self, case, params, files, folder, screen=None):
        return AdbRun(self, case, params, files, folder)

    def close(self):
        pass

    def screenshot(self):
        return self.run("exec-out", "screencap -p", binary=True)


class AdbRun:
    def __init__(self, device, case, params, files, folder):
        self.device, self.folder, self.offset, self.tail = device, folder, 0, b""
        self.id = re.sub(r"[^A-Za-z0-9_-]", "_", folder.parent.name + "_" + folder.name)
        self.remote = f"{ROOT}/{self.id}"
        device.shell(f"mkdir -p {self.remote}/in")
        for f in files:
            device.run("push", str(f), f"{self.remote}/in/", timeout=600)
        extras = ["--es mode test", f"--es case {case}", f"--es id {self.id}"]
        for k, v in params.items():
            kind = "--ez" if isinstance(v, bool) else "--ei" if isinstance(v, int) else "--es"
            extras.append(f"{kind} {k} {shlex.quote(str(v).lower() if isinstance(v, bool) else str(v))}")
        out = device.shell(f"am start -n {ACTIVITY} " + " ".join(extras))
        if "Error" in out:
            raise DeviceError("App 打不開：" + out.strip())
        self.started = time.monotonic()

    def events(self):
        """上次呼叫之後新增的事件。"""
        path = f"{self.remote}/events.jsonl"
        data = self.device.run("exec-out", f"tail -c +{self.offset + 1} {path} 2>/dev/null || true", binary=True)
        self.offset += len(data)
        *lines, self.tail = (self.tail + data).split(b"\n")      # 最後一行可能還沒寫完
        return [json.loads(x) for x in lines if x]

    def done(self):
        if "yes" in self.device.shell(f"[ -f {self.remote}/report.json ] && echo yes || true"):
            return True
        if time.monotonic() - self.started > 5 and not self.device.shell(f"pidof {PACKAGE} || true").strip():
            log = self.device.shell("logcat -d -t 80 AndroidRuntime:E DEBUG:F '*:S'")
            (self.folder / "crash.txt").write_text(log, encoding="utf-8")
            raise DeviceError(f"App 當掉了，紀錄在 {self.folder / 'crash.txt'}")
        return False

    def collect(self, keep=False):
        """把結果拉回來；照片與影片可能有人臉，預設用完就從 Kebbi 刪掉。"""
        for name in ("report.json", "events.jsonl", "poses.json"):
            if "yes" in self.device.shell(f"[ -f {self.remote}/{name} ] && echo yes || true"):
                self.device.run("pull", f"{self.remote}/{name}", str(self.folder / name), timeout=300)
        if not keep:
            self.device.shell(f"rm -rf {self.remote}")

    def stop(self):
        self.device.shell(f"am start -n {ACTIVITY} --es mode stop")


class Pc:
    """在這台電腦上用同一套模型跑：沒有 Kebbi 也能量辨識準不準，或拿來和 Kebbi 的結果對照。"""
    name = "電腦"

    def __init__(self, movenet=None, cli=None):
        import extract_pose as x
        self.x = x
        local = REPO / "solo/app/src/main/assets/movenet_lightning_int8.tflite"
        path = movenet or (local if local.is_file() else None)
        self.pose = x.MoveNet(str(path)) if path else x.BlazePose(x.POSE_TASK)
        self.face = x.Face(x.FACE_TASK)
        self.cli = cli

    def clock(self):
        return 0

    def start(self, case, params, files, folder, screen=None):
        return PcRun(self, case, params, files, folder, screen)

    def close(self):
        self.pose.close()
        self.face.close()

    def scores(self, events):
        """blendshape 換成表情分數用的是 Java 核心，和 APK 同一份程式。"""
        library = REPO / "solo/library/dist/kebbi_motion_library.json"
        if self.cli:
            command = [*shlex.split(self.cli), "faces", str(library), str(events)]
        else:
            gradle = REPO / ("gradlew.bat" if os.name == "nt" else "gradlew")
            command = [str(gradle), "-q", ":solo-core:cli", f'--args=faces "{library}" "{events}"']
        p = subprocess.run(command, cwd=REPO, capture_output=True, text=True)
        if p.returncode:
            raise DeviceError("計算表情分數失敗（需要 JDK）：" + p.stderr.strip()[-800:])


class PcRun:
    def __init__(self, device, case, params, files, folder, screen):
        self.device, self.folder, self.screen, self.read = device, folder, screen, 0
        self.path = folder / "events.jsonl"
        self.out = open(self.path, "w", encoding="utf-8")
        self.cancel = False
        job = getattr(self, "case_" + case, None)
        if job is None:
            raise DeviceError(f"「{case}」只能在 Kebbi 上測")
        self.thread = threading.Thread(target=self.work, args=(job, params, files), daemon=True)
        self.thread.start()

    def work(self, job, params, files):
        start, cpu = now(), time.process_time()
        try:
            report = job(files, **params)
        except Exception as e:      # 和 APK 一樣寫進報告，由主程式決定怎麼呈現
            report = {"error": f"{type(e).__name__}: {e}"}
        self.out.close()
        wall = now() - start
        self.report = {**report, "device": "PC", "wallMs": round(wall),
                       "cpuCores": round((time.process_time() - cpu) * 1000 / wall, 2)}

    def event(self, kind, **o):
        self.out.write(json.dumps({**o, "type": kind, "t": round(now())}) + "\n")
        self.out.flush()

    def events(self):
        lines = self.path.read_text(encoding="utf-8").splitlines(keepends=True)
        new = [json.loads(x) for x in lines[self.read:] if x.endswith("\n")]
        self.read += len(new)
        return new

    def done(self):
        return not self.thread.is_alive()

    def collect(self, keep=False):
        self.device.scores(self.path)
        (self.folder / "report.json").write_text(json.dumps(self.report, ensure_ascii=False, indent=2), encoding="utf-8")

    def stop(self):
        self.cancel = True

    def look(self, rgb, t=None):
        """t 是連續影像的時間；單張照片不給。"""
        a = now()
        k = self.device.pose.detect_still(rgb) if t is None else self.device.pose.detect(rgb, t)
        b = now()
        face = self.device.face.detect(rgb, k)
        c = now()
        o = {"k": self.device.x.points(k)}
        if face:
            o["b"] = face
        return o, b - a, c - b

    def case_images(self, files):
        from images import read
        for i, f in enumerate(sorted(files)):
            rgb = read(f)
            if i == 0:
                self.look(rgb)      # 暖機
            o, pose_ms, face_ms = self.look(rgb)
            self.event("image", file=f.name, poseMs=pose_ms, faceMs=face_ms, **o)
        return {"engine": self.device.pose.name}

    def case_video(self, files):
        self.device.pose.reset()
        start = now()
        out = self.device.x.analyze(files[0], self.device.pose, self.device.face)
        (self.folder / "poses.json").write_text(json.dumps(out), encoding="utf-8")
        for f in out["faces"]:      # 只為了用同一個程式換算表情分數
            self.event("video_face", videoMs=f["t"], **({"b": f["b"]} if f["b"] else {}))
        return {"engine": self.device.pose.name, "wallMs": round(now() - start),
                "videoMs": out["frames"][-1]["t"] if out["frames"] else 0}

    def case_camera(self, files, seconds):
        """沒有真的鏡頭：直接讀「螢幕」上正在顯示的圖。"""
        self.device.pose.reset()
        start, frames, face_runs = now(), 0, 0
        while now() - start < seconds * 1000 and not self.cancel:
            taken, rgb = now(), self.screen.current
            o, pose_ms, face_ms = self.look(rgb, taken)
            face = {"b": o.pop("b")} if "b" in o else {}
            self.event("pose", taken=round(taken), inferMs=pose_ms, **o)
            self.event("face", taken=round(taken), inferMs=face_ms, **face)
            frames += 1
        s = (now() - start) / 1000
        return {"engine": self.device.pose.name, "frames": frames, "fps": round(frames / s, 1), "faceFps": round(frames / s, 1)}


def now():
    """這台電腦的時鐘，毫秒。"""
    return time.monotonic() * 1000
