"""測試照片：讀檔、整理成一致的格式、顯示在電腦螢幕上。"""
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np

LABELS = ("neutral", "happy", "surprised", "angry", "sad")      # 同 FaceTrack.NAMES
NOBODY = "none"
SUFFIXES = {".jpg", ".jpeg", ".png", ".webp", ".bmp"}
MAX_SIDE = 1280


@dataclass
class Photo:
    source: str         # 報告裡顯示的名稱
    label: str | None   # 五種表情之一、none（沒有人），或沒有標記
    file: Path          # 整理過的檔案


def read(path):
    """RGB。imdecode 會照 EXIF 轉正；先讀成位元組是因為 Windows 的 imread 不能讀中文路徑。"""
    bgr = cv2.imdecode(np.fromfile(str(path), np.uint8), cv2.IMREAD_COLOR)
    if bgr is None:
        raise ValueError(f"不是圖片：{path}")
    return cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)


def prepare(folder, out):
    """
    folder/<標記>/*.jpg 的資料夾名稱就是正確答案；直接放在 folder 裡的照片沒有答案，只看有沒有偵測到。
    檔名改成流水號，Kebbi 上不會留下原本的檔名。
    """
    folder = Path(folder)
    if not folder.is_dir():
        raise SystemExit(f"沒有這個資料夾：{folder}")
    found = [(p, None) for p in folder.iterdir()] + [(p, n) for n in (*LABELS, NOBODY) for p in (folder / n).glob("*")]
    found = sorted((p, n) for p, n in found if p.suffix.lower() in SUFFIXES) if found else []
    if not found:
        raise SystemExit(f"{folder} 裡沒有照片。子資料夾名稱要是：{'、'.join((*LABELS, NOBODY))}")
    out.mkdir(parents=True)
    photos = []
    for i, (p, label) in enumerate(found):
        rgb = read(p)
        s = MAX_SIDE / max(rgb.shape[:2])
        if s < 1:
            rgb = cv2.resize(rgb, None, fx=s, fy=s, interpolation=cv2.INTER_AREA)
        f = out / f"{i:04d}.jpg"
        f.write_bytes(cv2.imencode(".jpg", cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, 95])[1])
        photos.append(Photo(str(p.relative_to(folder)), label, f))
    return photos


class Screen:
    """把照片全螢幕顯示給 Kebbi 的鏡頭看。window=False 時不開視窗，只記住現在顯示什麼。"""
    BLANK = np.full((720, 1280, 3), 128, np.uint8)

    def __init__(self, window):
        self.window, self.current = window, self.BLANK
        if window:
            cv2.namedWindow("kebbi", cv2.WINDOW_NORMAL)
            cv2.setWindowProperty("kebbi", cv2.WND_PROP_FULLSCREEN, cv2.WINDOW_FULLSCREEN)

    def show(self, rgb):
        h, w = self.BLANK.shape[:2]     # 補邊而不是拉伸，臉不會變形
        s = min(w / rgb.shape[1], h / rgb.shape[0])
        small = cv2.resize(rgb, (round(rgb.shape[1] * s), round(rgb.shape[0] * s)), interpolation=cv2.INTER_AREA)
        canvas = self.BLANK.copy()
        y, x = (h - small.shape[0]) // 2, (w - small.shape[1]) // 2
        canvas[y:y + small.shape[0], x:x + small.shape[1]] = small
        self.current = canvas
        self.wait(1)

    def wait(self, ms):
        """視窗要靠 waitKey 才會更新。"""
        if self.window:
            cv2.imshow("kebbi", cv2.cvtColor(self.current, cv2.COLOR_RGB2BGR))
            cv2.waitKey(max(1, int(ms)))
        else:
            import time
            time.sleep(ms / 1000)

    def close(self):
        if self.window:
            cv2.destroyAllWindows()
