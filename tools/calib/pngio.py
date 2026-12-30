# -*- coding: utf-8 -*-
"""PNG 自实现编解码器（numpy + zlib，无第三方依赖）。

对应任务书 F 的 PC 环节与 CALIBRATION_FORMAT.md 第 1/3 节：
App 采集图像为全分辨率 8-bit RGB 无损 PNG，PC 侧需在纯 Python + numpy
环境读取；本模块即该读取/写入层。

支持范围（自实现）：
- 读取：非隔行 PNG，位深 8/16，颜色类型 0(灰度) / 2(RGB) / 4(灰度+A) / 6(RGBA)；
  16-bit 统一取高字节降为 8-bit（标定角点检测不需要 16-bit 动态范围）。
- 写入：8-bit 灰度 / RGB / RGBA，非隔行，filter=0（无损，便于本工具自测与回读）。
- 五种 PNG 行过滤器（None/Sub/Up/Average/Paeth）均以 numpy 向量化实现；
  对全 filter=0 的常见情况走快速路径。
- 不支持的变体（隔行 Adam7、调色板 color_type=3、位深 1/2/4）抛
  PngUnsupportedError；若本机装有 Pillow，可显式启用 Pillow 兜底
  （README 已说明该可选项；核心算法不依赖 Pillow）。

本机实测：bundled Python 3.12 + numpy 2.3.5，无 Pillow 也可完成全流程。
"""
from __future__ import annotations

import struct
import zlib

import numpy as np

PNG_SIG = b"\x89PNG\r\n\x1a\n"

# 颜色类型 -> 通道数
_COLOR_CHANNELS = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}
_VALID_BIT_DEPTHS = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}


class PngError(Exception):
    """PNG 格式错误。"""


class PngUnsupportedError(PngError):
    """本模块自实现未覆盖的 PNG 变体（可用 Pillow 兜底）。"""


def have_pillow() -> bool:
    try:
        import PIL  # noqa: F401
        return True
    except Exception:
        return False


def _check_crc(chunk_type: bytes, data: bytes, crc: int) -> None:
    expect = zlib.crc32(chunk_type + data) & 0xFFFFFFFF
    if expect != (crc & 0xFFFFFFFF):
        raise PngError("PNG chunk CRC 校验失败: %r" % (chunk_type,))


def _paeth(a: np.ndarray, b: np.ndarray, c: np.ndarray) -> np.ndarray:
    """Paeth 预测器（PNG 规范 9.4），全部为 int32 数组。"""
    p = a + b - c
    pa = np.abs(p - a)
    pb = np.abs(p - b)
    pc = np.abs(p - c)
    # 规范：取 pa<=pb 且 pa<=pc 时为 a；否则 pb<=pc 时为 b；否则 c
    return np.where((pa <= pb) & (pa <= pc), a, np.where(pb <= pc, b, c))


def _unfilter_all_rows(ftype: np.ndarray, data: np.ndarray, width: int, height: int,
                       bpp_bytes: int, row_bytes: int) -> np.ndarray:
    """对整幅图做 PNG 反过滤，返回 (H, row_bytes) uint8。

    使用"反对角线波前"把逐行递推向量化：同一反对角线上所有像素的
    左邻/上邻/左上邻都已解出，可一次算完。全部 filter 类型统一处理。
    """
    # 拆成 (H, W, bpp) 便于按"通道字节车道"独立递推（filter 的左邻步长 = bpp）
    raw = data.reshape(height, width, bpp_bytes)
    out = np.empty((height, width, bpp_bytes), dtype=np.uint8)
    has_fast = bool(np.all(ftype == 0))
    if has_fast:
        # 快速路径：所有行 None filter，无预测
        out[:] = raw
        return out.reshape(height, row_bytes)

    W, H, B = width, height, bpp_bytes
    # 复用缓冲区减少分配
    for k in range(B):
        lane = raw[:, :, k]
        lane_out = out[:, :, k]
        for d in range(W + H - 1):
            y0 = max(0, d - (W - 1))
            y1 = min(H - 1, d)
            ys = np.arange(y0, y1 + 1, dtype=np.intp)
            xs = d - ys
            n = ys.size
            a = np.zeros(n, dtype=np.int32)
            b = np.zeros(n, dtype=np.int32)
            c = np.zeros(n, dtype=np.int32)
            m = xs >= 1
            if m.any():
                a[m] = lane_out[ys[m], xs[m] - 1]
            m = ys >= 1
            if m.any():
                b[m] = lane_out[ys[m] - 1, xs[m]]
            m = (xs >= 1) & (ys >= 1)
            if m.any():
                c[m] = lane_out[ys[m] - 1, xs[m] - 1]
            f = ftype[ys].astype(np.int32)
            pred = np.select(
                [f == 0, f == 1, f == 2, f == 3, f == 4],
                [np.zeros(n, dtype=np.int32), a, b, (a + b) >> 1, _paeth(a, b, c)],
                default=np.zeros(n, dtype=np.int32),
            )
            lane_out[ys, xs] = (lane[ys, xs].astype(np.int32) + pred) & 0xFF
    return out.reshape(height, row_bytes)


def _decode_raw(raw: bytes, width: int, height: int, bit_depth: int, color_type: int) -> np.ndarray:
    """把 zlib 解压后的原始扫描行解码成 (H, W, channels) uint8 数组。"""
    channels = _COLOR_CHANNELS[color_type]
    bits_per_pixel = channels * bit_depth
    bpp_bytes = max(1, bits_per_pixel // 8)  # 过滤步长（字节）；低位深按整字节
    row_bytes = (width * bits_per_pixel + 7) // 8
    expect = height * (1 + row_bytes)
    if len(raw) < expect:
        raise PngError("PNG IDAT 数据不足: 期望 %d 字节，实际 %d" % (expect, len(raw)))
    arr = np.frombuffer(raw[:expect], dtype=np.uint8).reshape(height, 1 + row_bytes)
    ftype = arr[:, 0].copy()
    data = arr[:, 1:].copy()
    unf = _unfilter_all_rows(ftype, data, width, height, bpp_bytes, row_bytes)

    if bit_depth == 8:
        pix = unf.reshape(height, width * channels).reshape(height, width, channels)
        return pix
    if bit_depth == 16:
        # 取高字节（>>8），保留 8-bit 精度即可满足角点检测
        pix = unf.reshape(height, width, channels, 2)[:, :, :, 0]
        return pix
    # 1/2/4-bit 灰度不在自实现范围内（标定图像均为 8-bit RGB），交给 Pillow 兜底
    raise PngUnsupportedError("暂不支持 bit_depth=%d 的 PNG，请用 Pillow 兜底或转 8-bit" % bit_depth)


def _decode_png_self(path: str) -> dict:
    with open(path, "rb") as f:
        blob = f.read()
    if blob[:8] != PNG_SIG:
        raise PngError("不是 PNG 文件: %s" % path)
    pos = 8
    width = height = bit_depth = color_type = interlace = None
    idat = []
    plte = None
    while pos + 8 <= len(blob):
        length = struct.unpack(">I", blob[pos:pos + 4])[0]
        ctype = blob[pos + 4:pos + 8]
        cdata = blob[pos + 8:pos + 8 + length]
        crc = struct.unpack(">I", blob[pos + 8 + length:pos + 12 + length])[0]
        _check_crc(ctype, cdata, crc)
        pos += 12 + length
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, comp, filt, interlace = struct.unpack(">IIBBBBB", cdata)
            if comp != 0 or filt != 0:
                raise PngUnsupportedError("PNG 压缩/过滤方法非 0")
        elif ctype == b"IDAT":
            idat.append(cdata)
        elif ctype == b"PLTE":
            plte = cdata
        elif ctype == b"IEND":
            break
    if width is None:
        raise PngError("PNG 缺少 IHDR")
    if interlace != 0:
        raise PngUnsupportedError("不支持隔行 PNG(Adam7)，请用 Pillow 兜底")
    if bit_depth not in _VALID_BIT_DEPTHS.get(color_type, ()):
        raise PngUnsupportedError("不支持的位深/颜色类型: bit_depth=%s color_type=%s" % (bit_depth, color_type))
    if color_type == 3:
        raise PngUnsupportedError("不支持调色板 PNG(color_type=3)，请用 Pillow 兜底")
    raw = zlib.decompress(b"".join(idat))
    pix = _decode_raw(raw, width, height, bit_depth, color_type)
    mode = {0: "L", 2: "RGB", 4: "LA", 6: "RGBA"}[color_type]
    return {"pixels": pix, "mode": mode, "width": width, "height": height, "source": "self"}


def read_png(path: str, allow_pillow: bool = True) -> dict:
    """读取 PNG，返回 dict(pixels=(H,W,C) uint8, mode, width, height, source)。

    自实现优先；遇到未覆盖变体且 allow_pillow=True 时尝试 Pillow 兜底，
    兜底失败则抛 PngUnsupportedError。
    """
    try:
        return _decode_png_self(path)
    except PngUnsupportedError:
        if allow_pillow and have_pillow():
            from PIL import Image  # type: ignore
            with Image.open(path) as im:
                im.load()
                mode = im.mode
                if mode in ("1", "L"):
                    arr = np.asarray(im.convert("L"), dtype=np.uint8)[:, :, None]
                    return {"pixels": arr, "mode": "L", "width": im.width,
                            "height": im.height, "source": "pillow"}
                arr = np.asarray(im.convert("RGB"), dtype=np.uint8)
                return {"pixels": arr, "mode": "RGB", "width": im.width,
                        "height": im.height, "source": "pillow"}
        raise


def read_png_rgb(path: str, allow_pillow: bool = True) -> np.ndarray:
    """读取为 (H,W,3) uint8 RGB。灰度/灰度A 自动扩展，RGBA 丢弃 alpha。"""
    info = read_png(path, allow_pillow=allow_pillow)
    pix = info["pixels"]
    c = pix.shape[2]
    if c == 3:
        return pix
    if c == 1:
        return np.repeat(pix, 3, axis=2)
    if c == 2:
        return np.repeat(pix[:, :, :1], 3, axis=2)
    if c == 4:
        return pix[:, :, :3]
    raise PngError("未知通道数: %d" % c)


def imread_gray(path: str, allow_pillow: bool = True) -> np.ndarray:
    """读取为 float64 灰度（0~255），Rec.601 亮度权重。"""
    rgb = read_png_rgb(path, allow_pillow=allow_pillow).astype(np.float64)
    return rgb[:, :, 0] * 0.299 + rgb[:, :, 1] * 0.587 + rgb[:, :, 2] * 0.114


def _chunk(ctype: bytes, data: bytes) -> bytes:
    return (struct.pack(">I", len(data)) + ctype + data +
            struct.pack(">I", zlib.crc32(ctype + data) & 0xFFFFFFFF))


def write_png(path: str, pixels: np.ndarray, compress_level: int = 6) -> None:
    """写 8-bit 非隔行 PNG。pixels 支持 (H,W) / (H,W,3) / (H,W,4)。

    为便于自测与无损回读，统一使用 filter=0（不使用自适应过滤）。
    """
    arr = np.asarray(pixels)
    if arr.dtype != np.uint8:
        raise PngError("write_png 仅支持 uint8 数据，收到 %s" % arr.dtype)
    if arr.ndim == 2:
        color_type, channels = 0, 1
    elif arr.ndim == 3 and arr.shape[2] in (1, 2, 3, 4):
        channels = arr.shape[2]
        color_type = {1: 0, 2: 4, 3: 2, 4: 6}[channels]
        if channels == 1:
            arr = arr[:, :, 0]
    else:
        raise PngError("write_png 不支持形状 %r" % (arr.shape,))
    h, w = arr.shape[0], arr.shape[1]
    raw = arr.reshape(h, w * channels)
    # filter=0：每行前置 0
    scan = np.empty((h, 1 + w * channels), dtype=np.uint8)
    scan[:, 0] = 0
    scan[:, 1:] = raw
    comp = zlib.compress(scan.tobytes(), compress_level)
    ihdr = struct.pack(">IIBBBBB", w, h, 8, color_type, 0, 0, 0)
    blob = PNG_SIG + _chunk(b"IHDR", ihdr) + _chunk(b"IDAT", comp) + _chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(blob)


def write_png_rgb(path: str, pixels: np.ndarray, compress_level: int = 6) -> None:
    write_png(path, pixels, compress_level=compress_level)


def png_luma_info(path: str) -> dict:
    """诊断信息：位深/颜色类型/尺寸（不完整解码，仅读 IHDR）。"""
    with open(path, "rb") as f:
        blob = f.read(33)
    if blob[:8] != PNG_SIG:
        raise PngError("不是 PNG 文件: %s" % path)
    width, height, bit_depth, color_type, comp, filt, interlace = struct.unpack(">IIBBBBB", blob[16:29])
    return {"width": width, "height": height, "bit_depth": bit_depth,
            "color_type": color_type, "interlace": interlace}
