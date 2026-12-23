"""只用 Python 標準函式庫讀 USB 鏡頭（V4L2，MJPEG）。

不需要 OpenCV：直接向鏡頭要 MJPEG 格式，每一幀就是一張 JPEG，瀏覽器可以直接顯示。
只支援 Linux、x86_64（struct 大小依 64 位元排列）。

    cam = V4L2Camera("/dev/video0", 640, 480)
    jpeg = cam.read()      # bytes
    cam.close()
"""

from __future__ import annotations

import fcntl
import mmap
import os
import select
import struct
import time

# ioctl 編號（_IOWR('V', n, size)），x86_64
VIDIOC_QUERYCAP = 0x80685600
VIDIOC_S_FMT = 0xC0D05605
VIDIOC_REQBUFS = 0xC0145608
VIDIOC_QUERYBUF = 0xC0585609
VIDIOC_QBUF = 0xC058560F
VIDIOC_DQBUF = 0xC0585611
VIDIOC_STREAMON = 0x40045612
VIDIOC_STREAMOFF = 0x40045613
VIDIOC_S_PARM = 0xC0CC5616

BUF_TYPE_VIDEO_CAPTURE = 1
MEMORY_MMAP = 1
FIELD_ANY = 0
PIX_FMT_MJPEG = int.from_bytes(b"MJPG", "little")

TIMESTAMP_MASK = 0xE000            # v4l2_buffer.flags 裡時間戳記的種類
TIMESTAMP_MONOTONIC = 0x2000

V4L2_BUFFER_SIZE = 88
V4L2_FORMAT_SIZE = 208

# 有些 UVC 鏡頭的 MJPEG 幀省略 Huffman 表（JPEG 標準 Annex K 的預設表），
# 瀏覽器會解不開，所以缺的時候補上。
_DHT = bytes.fromhex(
    "ffc401a2"
    "0000010501010101010100000000000000000102030405060708090a0b"
    "100002010303020403050504040000017d"
    "01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282"
    "090a161718191a25262728292a3435363738393a434445464748494a535455565758595a"
    "636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4"
    "a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3"
    "e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa"
    "0100030101010101010101010000000000000102030405060708090a0b"
    "1100020102040403040705040400010277"
    "000102031104052131061241510761711322328108144291a1b1c109233352f0156272"
    "d10a162434e125f11718191a262728292a35363738393a434445464748494a5354555657"
    "58595a636465666768696a737475767778797a82838485868788898a9293949596979899"
    "9aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9"
    "dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa"
)


def fix_jpeg(frame: bytes) -> bytes:
    """MJPEG 幀沒有 Huffman 表時補上標準表。"""
    head = frame[:2048]
    if b"\xff\xc4" in head or not frame.startswith(b"\xff\xd8"):
        return frame
    sos = frame.find(b"\xff\xda")
    if sos < 0:
        return frame
    return frame[:sos] + _DHT + frame[sos:]


class V4L2Camera:
    def __init__(self, device: str = "/dev/video0", width: int = 640, height: int = 480,
                 fps: int = 15, buffers: int = 4):
        self.fd = os.open(device, os.O_RDWR | os.O_NONBLOCK)
        self._maps: list[mmap.mmap] = []
        try:
            self._setup(width, height, fps, buffers)
        except Exception:
            self.close()
            raise

    def _setup(self, width, height, fps, buffers):
        # 格式：MJPEG
        fmt = bytearray(V4L2_FORMAT_SIZE)
        struct.pack_into("I", fmt, 0, BUF_TYPE_VIDEO_CAPTURE)
        struct.pack_into("IIII", fmt, 8, width, height, PIX_FMT_MJPEG, FIELD_ANY)
        fcntl.ioctl(self.fd, VIDIOC_S_FMT, fmt)
        self.width, self.height, pixfmt = struct.unpack_from("III", fmt, 8)
        if pixfmt != PIX_FMT_MJPEG:
            raise RuntimeError("這個鏡頭不支援 MJPEG")

        # 幀率（v4l2_streamparm：type + capture.timeperframe numerator/denominator 在 offset 8）
        parm = bytearray(204)
        struct.pack_into("I", parm, 0, BUF_TYPE_VIDEO_CAPTURE)
        struct.pack_into("II", parm, 8, 1, fps)
        try:
            fcntl.ioctl(self.fd, VIDIOC_S_PARM, parm)
        except OSError:
            pass

        req = bytearray(struct.pack("IIIIB3x", buffers, BUF_TYPE_VIDEO_CAPTURE, MEMORY_MMAP, 0, 0))
        fcntl.ioctl(self.fd, VIDIOC_REQBUFS, req)
        count = struct.unpack_from("I", req, 0)[0]

        for i in range(count):
            buf = self._buf(i)
            fcntl.ioctl(self.fd, VIDIOC_QUERYBUF, buf)
            offset = struct.unpack_from("I", buf, 64)[0]
            length = struct.unpack_from("I", buf, 72)[0]
            self._maps.append(mmap.mmap(self.fd, length, mmap.MAP_SHARED,
                                        mmap.PROT_READ | mmap.PROT_WRITE, offset=offset))
            fcntl.ioctl(self.fd, VIDIOC_QBUF, buf)

        fcntl.ioctl(self.fd, VIDIOC_STREAMON, struct.pack("I", BUF_TYPE_VIDEO_CAPTURE))
        self._streaming = True

    @staticmethod
    def _buf(index: int = 0) -> bytearray:
        b = bytearray(V4L2_BUFFER_SIZE)
        struct.pack_into("II", b, 0, index, BUF_TYPE_VIDEO_CAPTURE)
        struct.pack_into("I", b, 60, MEMORY_MMAP)
        return b

    def read(self, timeout: float = 5.0) -> bytes:
        """等下一幀，回傳 JPEG bytes。"""
        return self.read_timed(timeout)[0]

    def read_timed(self, timeout: float = 5.0) -> tuple[bytes, float, bool]:
        """等下一幀，回傳 (JPEG, 拍到的時間, 時間是否來自驅動程式)。

        時間和 time.monotonic() 同一個時鐘（秒）。UVC 驅動在收到這一幀的第一個封包時記時間，
        大約是曝光結束；驅動沒給 monotonic 時間時改用取到幀的當下，會晚一點。"""
        r, _, _ = select.select([self.fd], [], [], timeout)
        if not r:
            raise TimeoutError("鏡頭沒有回應")
        got = time.monotonic()
        buf = self._buf()
        fcntl.ioctl(self.fd, VIDIOC_DQBUF, buf)
        index, _, used, flags = struct.unpack_from("IIII", buf, 0)
        sec, usec = struct.unpack_from("qq", buf, 24)      # struct timeval timestamp
        data = self._maps[index][:used]
        fcntl.ioctl(self.fd, VIDIOC_QBUF, buf)
        t = sec + usec / 1e6
        kernel = flags & TIMESTAMP_MASK == TIMESTAMP_MONOTONIC and 0 <= got - t < 1.0
        return fix_jpeg(bytes(data)), (t if kernel else got), kernel

    def close(self):
        if getattr(self, "_streaming", False):
            try:
                fcntl.ioctl(self.fd, VIDIOC_STREAMOFF, struct.pack("I", BUF_TYPE_VIDEO_CAPTURE))
            except OSError:
                pass
            self._streaming = False
        for m in self._maps:
            m.close()
        self._maps.clear()
        if self.fd >= 0:
            os.close(self.fd)
            self.fd = -1


if __name__ == "__main__":
    import sys
    dev = sys.argv[1] if len(sys.argv) > 1 else "/dev/video0"
    cam = V4L2Camera(dev)
    t0 = time.time()
    n = 0
    frame = b""
    while time.time() - t0 < 3:
        frame = cam.read()
        n += 1
    cam.close()
    out = sys.argv[2] if len(sys.argv) > 2 else "snapshot.jpg"
    with open(out, "wb") as f:
        f.write(frame)
    print(f"{cam.width}x{cam.height}  {n / 3:.1f} fps  最後一幀 {len(frame)} bytes → {out}")
