"""在電腦上做「和 APK 相同的」影片分析，輸出 SoloCli 讀得懂的 pose.json。

用途：不接機器人就能把任何影片放進 MuJoCo 重播。
  python solo/tools/extract_pose.py 影片.mp4 out.json --face face_landmarker.task
  python solo/tools/extract_pose.py 影片.mp4 out.json --movenet movenet_lightning_int8.tflite

沒給 --movenet 時用 repo 內的 BlazePose Lite，和 APK 沒放 MoveNet 模型時一樣。
需要：pip install opencv-python-headless numpy mediapipe（用 MoveNet 再加 ai-edge-litert）
"""
import argparse
import json
from pathlib import Path

import cv2
import numpy as np

POSE_TASK = Path(__file__).resolve().parents[2] / "app/src/main/assets/pose_landmarker_lite.task"
STEP_MS = 100           # 同 VideoAnalyzer.STEP_MS
FACE_EVERY = 3          # 同 VideoAnalyzer.FACE_EVERY
BLAZE_SIZE = 320        # 同 BlazePoseEngine.SIZE
FACE_SIZE = 256         # 同 FaceEngine.SIZE
# BlazePose 33 點 → COCO 17 點
BLAZE_TO_COCO = [0, 2, 5, 7, 8, 11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28]


def sample(img, cx, cy, side, size):
    """同 YuvFrame.sample：正方形裁切縮放，超出畫面補黑。"""
    s = size / side
    m = np.float32([[s, 0, size / 2 - cx * s], [0, s, size / 2 - cy * s]])
    return cv2.warpAffine(img, m, (size, size), flags=cv2.INTER_AREA if s < 0.5 else cv2.INTER_LINEAR)


class Crop:
    """同 CropTracker。"""

    def __init__(self, w, h):
        self.w, self.h = w, h
        self.reset()

    def reset(self):
        self.box = (self.w / 2, self.h / 2, float(max(self.w, self.h)))

    def update(self, k):
        self.reset()
        seen = k[k[:, 2] > 0.3]
        if (k[[5, 6, 11, 12], 2] > 0.3).sum() >= 2 and len(seen) >= 6:
            lo, hi = seen[:, :2].min(0), seen[:, :2].max(0)
            self.box = (*(lo + hi) / 2, min(self.box[2], max(160.0, 1.6 * (hi - lo).max())))


class MoveNet:
    name = "MoveNet Lightning INT8"

    def __init__(self, path):
        from ai_edge_litert.interpreter import Interpreter
        self.net = Interpreter(model_path=path, num_threads=4)
        self.net.allocate_tensors()
        self.i, self.o = self.net.get_input_details()[0], self.net.get_output_details()[0]
        self.crop = None

    def detect(self, rgb, t):
        self.crop = self.crop or Crop(rgb.shape[1], rgb.shape[0])
        cx, cy, side = self.crop.box
        self.net.set_tensor(self.i["index"], sample(rgb, cx, cy, side, 192)[None].astype(self.i["dtype"]))
        self.net.invoke()
        o = self.net.get_tensor(self.o["index"])[0, 0]
        k = np.stack([cx + (o[:, 1] - 0.5) * side, cy + (o[:, 0] - 0.5) * side, o[:, 2]], 1)
        self.crop.update(k)
        return k


class BlazePose:
    name = "MediaPipe Pose Lite"

    def __init__(self, path):
        import mediapipe as mp
        from mediapipe.tasks.python import BaseOptions, vision
        self.mp = mp
        self.net = vision.PoseLandmarker.create_from_options(vision.PoseLandmarkerOptions(
            base_options=BaseOptions(model_asset_path=str(path)), running_mode=vision.RunningMode.VIDEO))

    def detect(self, rgb, t):
        h, w = rgb.shape[:2]
        side = max(w, h)
        img = np.ascontiguousarray(sample(rgb, w / 2, h / 2, side, BLAZE_SIZE))
        r = self.net.detect_for_video(self.mp.Image(image_format=self.mp.ImageFormat.SRGB, data=img), int(t))
        if not r.pose_landmarks:
            return np.zeros((17, 3))
        p = [r.pose_landmarks[0][i] for i in BLAZE_TO_COCO]
        k = np.array([[w / 2 + (q.x - 0.5) * side, h / 2 + (q.y - 0.5) * side, q.visibility * 0.5] for q in p])
        # BlazePose 會猜畫面外的點在哪，不可信；×0.5 讓 visibility 0.5 對上 PoseCleaner 的門檻 0.25
        k[(k[:, 0] < 0) | (k[:, 1] < 0) | (k[:, 0] > w) | (k[:, 1] > h), 2] = 0
        return k


class Face:
    def __init__(self, path):
        import mediapipe as mp
        from mediapipe.tasks.python import BaseOptions, vision
        self.mp = mp
        self.net = vision.FaceLandmarker.create_from_options(vision.FaceLandmarkerOptions(
            base_options=BaseOptions(model_asset_path=str(path)), output_face_blendshapes=True))

    def detect(self, rgb, k):
        """臉的位置由人體關鍵點決定，同 FaceEngine；沒看到鼻子（例如臉部特寫）就找整張畫面。"""
        ears = abs(k[3, 0] - k[4, 0]) if min(k[3, 2], k[4, 2]) > 0.25 else 0
        shoulders = abs(k[5, 0] - k[6, 0]) if min(k[5, 2], k[6, 2]) > 0.25 else 0
        h, w = rgb.shape[:2]
        cx, cy, side = (*k[0, :2], max(2.4 * ears, 1.1 * shoulders, 64)) if k[0, 2] > 0.25 else (w / 2, h / 2, max(w, h))
        img = np.ascontiguousarray(sample(rgb, cx, cy, side, FACE_SIZE))
        r = self.net.detect(self.mp.Image(image_format=self.mp.ImageFormat.SRGB, data=img))
        return {c.category_name: round(c.score, 4) for c in r.face_blendshapes[0]} if r.face_blendshapes else None


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("video")
    ap.add_argument("out")
    ap.add_argument("--movenet")
    ap.add_argument("--face", help="face_landmarker.task；不給就不辨識表情")
    a = ap.parse_args()
    pose = MoveNet(a.movenet) if a.movenet else BlazePose(POSE_TASK)
    face = Face(a.face) if a.face else None
    cap = cv2.VideoCapture(a.video)
    fps = cap.get(cv2.CAP_PROP_FPS) or 30
    frames, faces, due, i, w, h = [], [], 0, 0, 0, 0
    while True:
        ok, bgr = cap.read()
        if not ok:
            break
        t, i = i * 1000 / fps, i + 1
        if t + 1 < due:
            continue
        due += STEP_MS
        rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
        h, w = rgb.shape[:2]
        k = pose.detect(rgb, t)
        if face and len(frames) % FACE_EVERY == 0:
            faces.append({"t": round(t), "b": face.detect(rgb, k)})
        frames.append({"t": round(t), "k": [[round(float(x), 1), round(float(y), 1), round(float(s), 3)] for x, y, s in k]})
    Path(a.out).write_text(json.dumps({"source": pose.name, "width": w, "height": h, "fps": 1000 / STEP_MS,
                                       "frames": frames, "faces": faces}))
    seen = sum(max(k[2] for k in f["k"]) > 0.3 for f in frames)
    print(f"{a.out}: {len(frames)} 幀，{seen} 幀看到人，{sum(bool(f['b']) for f in faces)}/{len(faces)} 次看到臉")


if __name__ == "__main__":
    main()
