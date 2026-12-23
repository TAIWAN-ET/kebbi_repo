#!/usr/bin/env python3
"""從電腦測試 Kebbi 上的鏡頭分析與表情辨識，並產生報告。機器人的馬達不會動。

  python kebbi_test.py info                         先看環境：模型、鏡頭、女媧服務版本
  python kebbi_test.py images 照片資料夾             標記好的照片：表情準確率、偵測率、耗時
  python kebbi_test.py video 影片.mp4                整支影片：分析速度，和電腦的結果差多少
  python kebbi_test.py screen 照片資料夾             照片顯示在電腦螢幕，用 Kebbi 真的鏡頭看：準確率與反應時間
  python kebbi_test.py camera --seconds 20 --expect happy     真人站在鏡頭前
  python kebbi_test.py nuwa --seconds 20 [--together]         女媧 Camera SDK 對照
  python kebbi_test.py faces [--names TTS_JoyA,TTS_AngerA]    確認臉部動畫名稱是否存在
  python kebbi_test.py faces --webcam 0 --repeat 3            另外用 webcam 拍螢幕，量換臉延遲
  python kebbi_test.py bench                        各步驟耗時
  python kebbi_test.py suite suite.json             照清單全部跑，並檢查是否達標

加 --pc 就改成在這台電腦上跑同一套模型，不需要 Kebbi（images、video、screen）。
結束代碼：0 = 完成且達標，1 = 有指標沒達標，2 = 測試本身失敗。說明見 solo/docs/testing.md。
"""
import argparse
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import images
import metrics
import report
import webcam
from devices import REPO, Adb, DeviceError, Pc, now

DEFAULTS = {"seconds": 20, "expect": None, "recognition": False, "together": False, "names": None,
            "dwell": 4.0, "gap": 1.0, "webcam": None, "roi": None, "repeat": 1, "limits": {}}
FACE_PLAY_S = 1.5 + 2.5 + 3.0       # FaceAnimationTest 每播一次：回預設臉、拍基準、播放
NEEDS_INPUT = {"images", "video", "screen"}
PC_CASES = NEEDS_INPUT


class Tester:
    def __init__(self, device, out, keep=False, reference=None):
        self.device, self.out, self.keep, self.reference = device, out, keep, reference

    def run(self, name, case, **options):
        """跑一個項目，回傳可以存成 JSON 的結果；失敗也回傳，不影響後面的項目。"""
        o = {**DEFAULTS, **options}
        folder = self.out / name
        folder.mkdir(parents=True)
        print(f"── {name}（{case}，{self.device.name}）", flush=True)
        result = {"name": name, "case": case, "device": self.device.name, "metrics": {}, "details": {}, "report": {}}
        try:
            result.update(getattr(self, case)(folder, o))
            if result["report"].get("error"):
                result["error"] = result["report"]["error"]
        except (DeviceError, ValueError) as e:
            result["error"] = str(e)
        r = result["report"]
        for key in ("memoryMb", "cpuCores"):
            if key in r:
                result["metrics"][key] = r[key]
        result["limits"] = check(result["metrics"], o["limits"])
        print(report.summary(result), flush=True)
        return result

    # ------------------------------------------------------------ 共用流程

    def start(self, folder, case, params=None, files=(), screen=None):
        return self.device.start(case, params or {}, files, folder, screen)

    def finish(self, run, timeout, each=None):
        """等到結束並取回結果。each(新事件) 用來在過程中做事。"""
        limit = time.monotonic() + timeout
        try:
            while not run.done():
                if time.monotonic() > limit:
                    run.stop()
                    raise DeviceError(f"超過 {timeout:.0f} 秒還沒完成")
                if each:
                    each(run.events())
                time.sleep(0.2 if each else 0.5)
        except KeyboardInterrupt:
            run.stop()
            raise
        run.collect(self.keep)
        folder = run.folder
        events = [json.loads(x) for x in (folder / "events.jsonl").read_text(encoding="utf-8").splitlines()]
        return events, json.loads((folder / "report.json").read_text(encoding="utf-8"))

    def simple(self, folder, case, params=None, timeout=120):
        events, r = self.finish(self.start(folder, case, params), timeout)
        return events, r

    # ------------------------------------------------------------ 測試項目

    def info(self, folder, o):
        return {"report": self.simple(folder, "info")[1]}

    def bench(self, folder, o):
        _, r = self.simple(folder, "bench", timeout=300)
        return {"report": r, "metrics": {k: v["median"] for k, v in r.items() if isinstance(v, dict) and "median" in v}}

    def images(self, folder, o):
        photos = images.prepare(o["input"], folder / "in")
        files = [p.file for p in photos]
        events, r = self.finish(self.start(folder, "images", files=files), 90 + 3 * len(photos))
        m, d = metrics.images(events, photos)
        if self.reference:
            sub = folder / "pc"
            sub.mkdir()
            other, _ = self.finish(self.reference.start("images", {}, files, sub), 90 + 3 * len(photos))
            _, pc = metrics.images(other, photos)
            both = [(d["results"][k], pc["results"][k]) for k in d["results"] if k in pc["results"]]
            m["pcLabelAgreement"] = metrics.ratio(sum(a["label"] == b["label"] for a, b in both), len(both))
            m["pcPointDiff"], m["pcPointDiffP95"] = metrics.agreement(
                [a["k"] for a, _ in both], [b["k"] for _, b in both], images.MAX_SIDE)
        self.forget(folder)
        return {"metrics": m, "details": d, "report": r}

    def video(self, folder, o):
        source = Path(o["input"])
        if not source.is_file():
            raise ValueError(f"沒有這支影片：{source}")
        # 檔名固定，Kebbi 上不會留下原本的檔名
        (folder / "in").mkdir()
        file = folder / "in" / ("video" + source.suffix.lower())
        file.write_bytes(source.read_bytes())
        _, r = self.finish(self.start(folder, "video", files=[file]), 1200)
        if r.get("error"):
            self.forget(folder)
            return {"report": r}
        poses = json.loads((folder / "poses.json").read_text(encoding="utf-8"))
        m, d = metrics.video(r, poses)
        if self.reference:
            sub = folder / "pc"
            sub.mkdir()
            self.finish(self.reference.start("video", {}, [file], sub), 1200)
            pc = json.loads((sub / "poses.json").read_text(encoding="utf-8"))
            pairs = [(a["k"], min(pc["frames"], key=lambda b: abs(b["t"] - a["t"]))["k"]) for a in poses["frames"]]
            m["pcPointDiff"], m["pcPointDiffP95"] = metrics.agreement(
                [a for a, _ in pairs], [b for _, b in pairs], max(poses["width"], poses["height"]))
        self.forget(folder)
        return {"metrics": m, "details": d, "report": r}

    def camera(self, folder, o):
        if o["expect"] not in (None, *images.LABELS):
            raise ValueError(f"--expect 只能是 {'、'.join(images.LABELS)}")
        events, r = self.finish(self.start(folder, "camera", {"seconds": o["seconds"]}), o["seconds"] + 60)
        m, d = metrics.camera(events, r, o["expect"])
        return {"metrics": m, "details": d, "report": r}

    def screen(self, folder, o):
        photos = [p for p in images.prepare(o["input"], folder / "in") if p.label != images.NOBODY]
        window = images.Screen(isinstance(self.device, Adb))
        shown = []
        try:
            offset = self.device.clock()
            spare = 3 + 0.2 * len(photos)       # 讀檔與換圖也要時間，鏡頭要開到最後一張看完
            seconds = round(len(photos) * (o["dwell"] + o["gap"]) + spare)
            run = self.start(folder, "camera", {"seconds": seconds}, screen=window)
            limit = time.monotonic() + 30
            while not run.events():     # 等鏡頭真的開始送畫面
                if run.done() or time.monotonic() > limit:
                    break
                window.wait(200)
            for p in photos:
                window.show(window.BLANK)
                window.wait(o["gap"] * 1000)
                a = now()
                window.show(images.read(p.file))
                window.wait(o["dwell"] * 1000)
                shown.append((p, a + offset, now() + offset))
            events, r = self.finish(run, 60 + spare)
        finally:
            window.close()
        m, d = metrics.screen(events, r, shown)
        self.forget(folder)
        return {"metrics": m, "details": d, "report": r}

    def nuwa(self, folder, o):
        params = {"seconds": o["seconds"], "recognition": o["recognition"], "together": o["together"]}
        events, r = self.simple(folder, "nuwa", params, o["seconds"] + 60)
        m, d = metrics.nuwa(r)
        examples = {}
        for e in events:
            if e["type"] == "nuwa":
                examples.setdefault(e["module"], e["data"])
        return {"metrics": m, "details": {**d, "examples": examples}, "report": r}

    def faces(self, folder, o):
        """看臉有沒有變：播放前拍兩張當基準（臉本來就會眨眼），播放中再拍，差異明顯大於基準才算有播。

        有 webcam 時另外量換臉延遲：webcam 對著 Kebbi 的螢幕一直拍，每一幀換成 Kebbi 的時間，
        和 face_start 事件比，算出從送出指令到臉開始變、變到一半要多久。"""
        import cv2
        import numpy as np
        shots, count = {}, {}

        def shoot(e, kind, n, wait):
            time.sleep(wait)
            key = (e["name"], e["api"])
            if kind == "before":
                count[key] = count.get(key, -1) + 1
            for i in range(n):
                png = self.device.screenshot()
                (folder / f"{e['name']}_{e['api']}_{count.get(key, 0)}_{kind}{i}.png").write_bytes(png)
                small = cv2.resize(cv2.imdecode(np.frombuffer(png, np.uint8), cv2.IMREAD_COLOR), (160, 90),
                                   interpolation=cv2.INTER_AREA)
                shots.setdefault(key, {}).setdefault(kind, []).append(small.astype(float))

        def each(events):
            for e in events:
                if e["type"] == "face_neutral":
                    shoot(e, "before", 2, 0)
                elif e["type"] == "face_start":
                    shoot(e, "during", 2, 0.6)

        names = o["names"].split(",") if o["names"] else None
        repeat = max(1, int(o["repeat"]))
        if repeat > 1:
            names = (names or library_faces()) * repeat
        cam = webcam.Webcam(o["webcam"], webcam.parse_roi(o["roi"])) if o["webcam"] is not None else None
        try:
            before = self.device.clock() if cam else 0
            run = self.start(folder, "faces", {"names": ",".join(names)} if names else {})
            plays = 2 * len(names or library_faces())
            events, r = self.finish(run, 120 + 1.5 * FACE_PLAY_S * plays, each)
            after = self.device.clock() if cam else 0
        finally:
            if cam:
                cam.close()
        rows = []
        for (name, api), s in shots.items():
            if len(s.get("before", [])) < 2 or not s.get("during"):
                continue
            usual = np.abs(s["before"][0] - s["before"][1]).mean()
            change = min(np.abs(d - b).mean() for d in s["during"] for b in s["before"])
            rows.append({"name": name, "api": api, "usual": round(usual, 1), "change": round(change, 1),
                         "visible": bool(change > max(2, 2 * usual))})
        names_seen = {x["name"] for x in rows}
        works = {x["name"] for x in rows if x["visible"]}
        m = {"animationsVisible": metrics.ratio(len(works), len(names_seen))}
        d = {"animations": rows}
        if cam:
            m_cam, d_cam = self.face_latency(folder, events, cam, (before + after) / 2, after - before)
            m.update(m_cam)
            d.update(d_cam)
        return {"metrics": m, "details": d, "report": r}

    def face_latency(self, folder, events, cam, offset, drift):
        plays = []
        for w in webcam.windows(events, offset):
            row, pictures = webcam.measure(w, cam.frames)
            plays.append(row)
            if pictures and self.keep:      # webcam 可能拍到人，加 --keep 才存
                import cv2
                i = sum(p["name"] == w["name"] and p["api"] == w["api"] for p in plays) - 1
                cv2.imwrite(str(folder / f"webcam_{w['name']}_{w['api']}_{i}.png"), cv2.hconcat(list(pictures)))
        summary = webcam.summarize(plays)
        half = [p["halfMs"] for p in plays if p.get("halfMs") is not None]
        onset = [p["onsetMs"] for p in plays if p.get("onsetMs") is not None]
        m = {"faceLatencyMs": webcam.med(half), "faceOnsetMs": webcam.med(onset),
             "faceLatencyMsMax": max(half) if half else None, "webcamFps": cam.fps()}
        for g in summary:
            if g["halfMs"] is not None:
                key = f"faceLatencyMs.{g['name']}"
                values = [p["halfMs"] for p in plays if p["name"] == g["name"] and p.get("halfMs") is not None]
                m[key] = webcam.med(values)
        return m, {"latency": summary, "plays": plays,
                   "webcam": {"frames": len(cam.frames), "size": cam.size, "roi": cam.roi,
                              "driverTimestamps": cam.driver_times == len(cam.frames),
                              "clockDriftMs": round(drift, 1)}}

    def forget(self, folder):
        """整理過的照片與影片只是中間檔，預設不留。"""
        if not self.keep:
            for f in (folder / "in").iterdir():
                f.unlink()
            (folder / "in").rmdir()


def library_faces():
    """動作庫裡的臉部動畫名稱（App 沒給 names 時播的就是這些）。"""
    library = json.loads((REPO / "solo/library/dist/kebbi_motion_library.json").read_text(encoding="utf-8"))
    return [v for v in library["faces"].values() if v]


def check(values, limits):
    """limits：{指標: [下限或 null, 上限或 null]}"""
    out = []
    for key, (low, high) in limits.items():
        v = values.get(key)
        ok = v is not None and (low is None or v >= low) and (high is None or v <= high)
        out.append({"metric": key, "value": v, "low": low, "high": high, "ok": ok})
    return out


def load_suite(path):
    """清單裡的 input 是相對於清單檔的位置。"""
    base = Path(path).resolve().parent
    cases = json.loads(Path(path).read_text(encoding="utf-8"))["cases"]
    names = [c["name"] for c in cases]
    if len(set(names)) != len(names):
        raise SystemExit("清單裡的 name 不能重複")
    for c in cases:
        unknown = set(c) - set(DEFAULTS) - {"name", "case", "input"}
        if unknown or c["case"] in NEEDS_INPUT and "input" not in c:
            raise SystemExit(f"清單項目「{c['name']}」有問題：{'不認得 ' + '、'.join(unknown) if unknown else '缺少 input'}")
        if "input" in c:
            c["input"] = str(base / c["input"])
    return cases


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("case", choices=["info", "images", "video", "screen", "camera", "nuwa", "faces", "bench", "suite"])
    ap.add_argument("input", nargs="?", help="照片資料夾、影片或 suite.json")
    ap.add_argument("--seconds", type=int, default=20, help="camera、nuwa 測幾秒")
    ap.add_argument("--expect", help="camera：鏡頭前的人正在做的表情")
    ap.add_argument("--recognition", action="store_true", help="nuwa：也測認人，結果會含家庭成員的名字")
    ap.add_argument("--together", action="store_true", help="nuwa：同時自己開鏡頭，看會不會衝突")
    ap.add_argument("--names", help="faces：逗號分隔的動畫名稱")
    ap.add_argument("--dwell", type=float, default=4.0, help="screen：每張顯示幾秒")
    ap.add_argument("--webcam", nargs="?", const="0", help="faces：用這台電腦的 webcam 拍 Kebbi 螢幕量換臉延遲；"
                    "可給編號或 /dev/video0，預設 0")
    ap.add_argument("--roi", help="faces：webcam 畫面裡 Kebbi 螢幕的範圍 x,y,寬,高（640×480 的座標）")
    ap.add_argument("--repeat", type=int, default=1, help="faces：每個動畫播幾輪，延遲取中位數")
    ap.add_argument("--pc", action="store_true", help="在這台電腦上跑，不用 Kebbi")
    ap.add_argument("--compare-pc", action="store_true", help="images、video：再用電腦跑一次，比較差多少")
    ap.add_argument("--movenet", help="電腦上用的 movenet_lightning_int8.tflite；要和 Kebbi 上用的模型一致才能比較")
    ap.add_argument("--java-cli", help="執行 SoloCli 的指令；預設用 gradlew")
    ap.add_argument("--serial", help="連了多台裝置時指定哪一台，例如 192.168.1.20:5555")
    ap.add_argument("--out", help="結果資料夾；預設 solo/testing/out/<時間>")
    ap.add_argument("--keep", action="store_true", help="保留 Kebbi 與電腦上的輸入照片、影片")
    a = ap.parse_args()
    sys.stdout.reconfigure(errors="replace")       # Windows 的主控台可能顯示不了某些字
    if (a.case in NEEDS_INPUT or a.case == "suite") and not a.input:
        ap.error("要指定照片資料夾、影片或 suite.json")
    if a.pc and a.case not in PC_CASES and a.case != "suite":
        ap.error(f"{a.case} 只能在 Kebbi 上測")
    if a.case == "suite":
        cases = load_suite(a.input)
        if a.pc:
            skipped = [c["name"] for c in cases if c["case"] not in PC_CASES]
            cases = [c for c in cases if c["case"] in PC_CASES]
            print("需要 Kebbi，略過：" + "、".join(skipped) if skipped else "", flush=True)
    else:
        options = {k: getattr(a, k) for k in ("seconds", "expect", "recognition", "together", "names", "dwell", "input",
                                              "webcam", "roi", "repeat")}
        cases = [{"name": a.case, "case": a.case, **options}]
    out = Path(a.out) if a.out else Path(__file__).resolve().parent / "out" / time.strftime("%Y%m%d_%H%M%S")
    if out.exists() and any(out.iterdir()):
        ap.error(f"{out} 不是空的")
    try:
        pc = Pc(a.movenet, a.java_cli) if a.pc or a.compare_pc else None
        tester = Tester(pc if a.pc else Adb(a.serial), out, a.keep, None if a.pc else pc)
    except DeviceError as e:
        print(e, file=sys.stderr)
        return 2
    results = [tester.run(**c) for c in cases]
    if pc:
        pc.close()
    (out / "result.json").write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding="utf-8")
    (out / "report.md").write_text(report.markdown(results), encoding="utf-8")
    print(f"報告：{out / 'report.md'}")
    if any("error" in r for r in results):
        return 2
    return 0 if all(x["ok"] for r in results for x in r["limits"]) else 1


if __name__ == "__main__":
    sys.exit(main())
