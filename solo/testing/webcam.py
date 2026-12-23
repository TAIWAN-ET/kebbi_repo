"""用電腦的 webcam 拍 Kebbi 的螢幕，量臉部動畫從送出指令到畫面真的變了要多久。

Kebbi 的 screenrecord 檔案裡沒有開機時間，對不上 App 的事件；webcam 的每一幀則有拍到的時間
（Linux 上來自驅動程式，和 time.monotonic() 同一個時鐘），再用 Adb.clock() 換成 Kebbi 的時間，
就能直接和 face_start 事件比。量到的是看的人真正看到臉變的時間，包含 Kebbi 螢幕本身的顯示延遲。

精確度大約是一幀（30 fps 約 33 ms）加上對時誤差（/proc/uptime 只到 10 ms，另有 adb 來回的一半）。
"""
import sys
import threading
import time
from statistics import median

import cv2
import numpy as np

from devices import DeviceError, now

SIDE = 160          # 畫面縮成長邊 160 像素再比，雜訊少也省記憶體
FLOOR = 8           # 每個像素的灰階差先扣掉這麼多，當作鏡頭雜訊
MIN_CHANGE = 0.5    # 播放時整個畫面平均的變化至少要比平常多這麼多灰階，才算看得出來
SUSTAIN_MS = 200    # 超過門檻後要持續這麼久才算數，眨眼不會被當成換臉
VISIBLE_MS = 300    # 看得出來 = 明顯的變化持續這麼久以上
BASE_SKIP_MS = 300  # face_neutral 之後先跳過一點，避免拍到上一個動畫收尾


class Webcam:
    """背景一直讀 webcam，留下縮小、模糊過的灰階畫面與拍到的時間（電腦時鐘，毫秒）。"""

    def __init__(self, source="0", roi=None, capture=None):
        if capture is None:
            index = int(source) if str(source).isdigit() else source
            linux = sys.platform.startswith("linux")
            capture = cv2.VideoCapture(index, cv2.CAP_V4L2) if linux else cv2.VideoCapture(index)
            capture.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*"MJPG"))
            capture.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
            capture.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
            capture.set(cv2.CAP_PROP_FPS, 30)
            if not capture.isOpened():
                raise DeviceError(f"開不了 webcam {source}")
        self.cap, self.roi = capture, roi
        self.frames, self.driver_times, self.failures = [], 0, 0
        self.size = None
        self.stopping = False
        limit = time.monotonic() + 15           # C270 第一幀要等好幾秒
        while not self.cap.grab():
            if time.monotonic() > limit:
                self.cap.release()
                raise DeviceError(f"webcam {source} 15 秒內沒有畫面")
            time.sleep(0.1)
        self.thread = threading.Thread(target=self.loop, daemon=True)
        self.thread.start()

    def loop(self):
        while not self.stopping:
            if not self.cap.grab():
                self.failures += 1
                time.sleep(0.01)
                continue
            got = now()
            stamp = self.cap.get(cv2.CAP_PROP_POS_MSEC)
            ok, image = self.cap.retrieve()
            if not ok:
                continue
            # Linux V4L2 的時間是驅動收到這一幀的時候，和 time.monotonic() 同一個時鐘；其他系統沒有，改用取到幀的當下
            driver = 0 <= got - stamp < 1000
            self.driver_times += driver
            self.size = image.shape[1], image.shape[0]
            self.frames.append((stamp if driver else got, shrink(image, self.roi)))

    def close(self):
        self.stopping = True
        self.thread.join(timeout=5)
        self.cap.release()

    def fps(self):
        t = [f[0] for f in self.frames]
        return round((len(t) - 1) / ((t[-1] - t[0]) / 1000), 1) if len(t) > 1 and t[-1] > t[0] else None


def shrink(image, roi=None):
    if image.ndim == 3:
        image = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
    if roi:
        x, y, w, h = roi
        image = image[y:y + h, x:x + w]
    scale = SIDE / max(image.shape[:2])
    small = cv2.resize(image, (max(1, round(image.shape[1] * scale)), max(1, round(image.shape[0] * scale))),
                       interpolation=cv2.INTER_AREA)
    return cv2.GaussianBlur(small, (5, 5), 0)


def parse_roi(text):
    if not text:
        return None
    try:
        x, y, w, h = (int(v) for v in text.split(","))
    except ValueError:
        raise ValueError("--roi 要寫成 x,y,寬,高，例如 120,40,400,260")
    if w <= 0 or h <= 0:
        raise ValueError("--roi 的寬、高要大於 0")
    return x, y, w, h


def windows(events, offset):
    """faces 的事件 → 每次播放的時間窗（電腦時鐘）。offset = Kebbi 時鐘 − 電腦時鐘。"""
    out, current = [], None
    for e in events:
        if e["type"] == "face_neutral":
            current = {"name": e["name"], "api": e["api"], "neutral": e["t"] - offset}
        elif current and e["type"] == "face_start":
            current["start"] = e["t"] - offset
        elif current and e["type"] == "face_end" and "start" in current:
            current["end"] = e["t"] - offset
            out.append(current)
            current = None
    return out


def crossing(points, level, sustain=SUSTAIN_MS):
    """第一次超過 level 並持續 sustain 毫秒的時間；在前一幀和這一幀之間線性內插。"""
    for i, (t, s) in enumerate(points):
        if s < level:
            continue
        rest = [x for x in points[i + 1:] if x[0] <= t + sustain]
        if not rest or any(x[1] < level for x in rest) or points[-1][0] < t + sustain:
            continue
        if i == 0:
            return t
        t0, s0 = points[i - 1]
        return t0 + (level - s0) / (s - s0) * (t - t0) if s > s0 else t
    return None


def measure(window, frames):
    """一次播放：以播放前的畫面為基準，看播放後畫面變了多少、什麼時候開始變。

    分數 = 每個像素和基準的灰階差（先扣掉鏡頭雜訊）整個畫面平均。noise 是播放前自己的起伏（例如眨眼），
    peak 是播放後最大的變化。開始變化 = 從 noise 往 peak 走了 20%，變化到一半 = 50%，都要持續一下才算。"""
    start, end = window["start"], window["end"]
    base = [img for t, img in frames if window["neutral"] + BASE_SKIP_MS <= t <= start - 20]
    row = {"name": window["name"], "api": window["api"], "baseFrames": len(base)}
    if len(base) < 3:
        return {**row, "visible": None, "error": "播放前的 webcam 畫面太少"}, None
    ref = np.median(np.stack(base), axis=0).astype(np.int16)

    def score(img):
        return float(np.mean(np.clip(np.abs(img.astype(np.int16) - ref) - FLOOR, 0, None)))

    noise = max(score(img) for img in base)
    after = [(t, img) for t, img in frames if start - 100 <= t <= end]
    points = [(t - start, score(img)) for t, img in after]
    peak = max((s for _, s in points), default=0.0)
    visible = crossing(points, max(2 * noise, noise + MIN_CHANGE), VISIBLE_MS) is not None
    row.update(noise=round(noise, 2), peak=round(peak, 2), visible=visible,
               curve=[[round(t), round(s, 2)] for t, s in points if t <= 1500])
    if not visible:
        return row, None
    onset = crossing(points, noise + 0.2 * (peak - noise))
    half = crossing(points, noise + 0.5 * (peak - noise))
    row.update(onsetMs=None if onset is None else round(onset), halfMs=None if half is None else round(half))
    best = max(range(len(points)), key=lambda i: points[i][1])
    return row, (ref.astype(np.uint8), after[best][1])


def summarize(rows):
    """每個動畫名稱 × API：播了幾次、幾次看得出來、延遲中位數。"""
    groups = {}
    for r in rows:
        groups.setdefault((r["name"], r["api"]), []).append(r)
    out = []
    for (name, api), rs in groups.items():
        onset = [r["onsetMs"] for r in rs if r.get("onsetMs") is not None]
        half = [r["halfMs"] for r in rs if r.get("halfMs") is not None]
        out.append({"name": name, "api": api, "plays": len(rs), "visible": sum(bool(r.get("visible")) for r in rs),
                    "onsetMs": med(onset), "halfMs": med(half),
                    "halfMinMs": min(half) if half else None, "halfMaxMs": max(half) if half else None})
    return out


def med(values):
    return round(median(values)) if values else None
