"""只用標準函式庫寫 MJPEG 的 AVI 檔：webcam 給的每一幀本來就是 JPEG，直接放進去，不用重新編碼。

    with MjpegAvi(path, 640, 480) as avi:
        avi.add(jpeg_bytes)
        ...
        avi.fps = 實際幀率      # 關檔時寫進檔頭

一般播放器（VLC、ffmpeg、OpenCV）都能開。幀率是平均值；每一幀的精確時間另外存在 CSV。
"""

from __future__ import annotations

import struct

AVIF_HASINDEX = 0x10
AVIIF_KEYFRAME = 0x10


class MjpegAvi:
    def __init__(self, path, width: int, height: int, fps: float = 15.0):
        self.f = open(path, "wb")
        self.width, self.height, self.fps = width, height, fps
        self.index: list[tuple[int, int]] = []     # (相對 movi 的位置, 大小)
        self.biggest = 0
        self.f.write(self._header())
        self.movi = self.f.tell() - 4               # 'movi' 這四個字的位置，idx1 的位置從這裡算

    def _header(self, movi_size: int = 4, riff_size: int = 0) -> bytes:
        n = len(self.index)
        fps = self.fps if self.fps > 0 else 15.0
        avih = struct.pack("<10I16x", round(1e6 / fps), 0, 0, AVIF_HASINDEX, n, 0, 1,
                           self.biggest, self.width, self.height)
        strh = struct.pack("<4s4sI2H8I4h", b"vids", b"MJPG", 0, 0, 0, 0, 1000, round(fps * 1000), 0, n,
                           self.biggest, 0xFFFFFFFF, 0, 0, 0, self.width, self.height)
        strf = struct.pack("<I2i2H4s5I", 40, self.width, self.height, 1, 24, b"MJPG",
                           self.width * self.height * 3, 0, 0, 0, 0)
        strl = _list(b"strl", _chunk(b"strh", strh) + _chunk(b"strf", strf))
        hdrl = _list(b"hdrl", _chunk(b"avih", avih) + strl)
        return b"RIFF" + struct.pack("<I", riff_size) + b"AVI " + hdrl + b"LIST" + struct.pack("<I", movi_size) + b"movi"

    def add(self, jpeg: bytes) -> None:
        self.index.append((self.f.tell() - self.movi, len(jpeg)))
        self.biggest = max(self.biggest, len(jpeg))
        self.f.write(_chunk(b"00dc", jpeg))

    def close(self) -> None:
        if self.f.closed:
            return
        movi_end = self.f.tell()
        self.f.write(b"idx1" + struct.pack("<I", 16 * len(self.index)))
        for offset, size in self.index:
            self.f.write(b"00dc" + struct.pack("<3I", AVIIF_KEYFRAME, offset, size))
        end = self.f.tell()
        self.f.seek(0)
        self.f.write(self._header(movi_end - self.movi, end - 8))
        self.f.close()

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()


def _chunk(fourcc: bytes, data: bytes) -> bytes:
    return fourcc + struct.pack("<I", len(data)) + data + (b"\0" if len(data) % 2 else b"")


def _list(kind: bytes, data: bytes) -> bytes:
    return b"LIST" + struct.pack("<I", len(data) + 4) + kind + data
