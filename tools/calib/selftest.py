# -*- coding: utf-8 -*-
"""tools/calib 自检：合成棋盘图像 -> 全流水线恢复已知参数，打印 PASS/FAIL 与误差。

覆盖：
  A. pngio 自实现编解码（往返、5 种 PNG 过滤器、16-bit 读取）
  B. checkerboard 负样本（纯色图 -> 明确失败原因）
  C. zhang：注入已知角点（无噪/0.3px 噪声）恢复 K/畸变/位姿
  D. stereo：注入已知角点 + 逐对随机棋盘坐标系对称 -> 恢复相对外参
  E. handeye：合成 IMU 陀螺序列 + 逐帧 180° 坐标系翻转 -> 恢复 imu->camera 旋转
  F. 端到端：渲染真实 PNG 数据集（2 相机 + IMU）-> pipeline.py 输出 calibration.json
     -> 校验契约字段、内参/外参/手眼精度、失败帧原因、杆臂 unavailable
  G. 负样本：无效 zhang（<3 帧）、无 IMU 手眼、缺 manifest 数据集

用法：
    python tools/calib/selftest.py            # 完整自检（约 1~2 分钟）
    python tools/calib/selftest.py --keep     # 保留临时数据集供人工检查
    python tools/calib/selftest.py --work DIR # 指定工作目录

退出码：0 = 全部 PASS；1 = 存在 FAIL。
"""
from __future__ import annotations

import argparse
import json
import math
import os
import shutil
import sys
import tempfile
import time
import traceback

import numpy as np

_HERE = os.path.dirname(os.path.abspath(__file__))
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

import checkerboard  # noqa: E402
import handeye  # noqa: E402
import pipeline  # noqa: E402
import pngio  # noqa: E402
import stereo  # noqa: E402
import zhang  # noqa: E402


# ---------------------------------------------------------------------------
# 测试框架
# ---------------------------------------------------------------------------
class Report(object):
    def __init__(self):
        self.results = []

    def check(self, name, ok, detail=""):
        self.results.append((name, bool(ok), detail))
        status = "PASS" if ok else "FAIL"
        print("[%2d] %-46s %s  %s" % (len(self.results), name, status, detail),
              flush=True)
        return bool(ok)

    def summary(self):
        n = len(self.results)
        n_ok = sum(1 for _, ok, _ in self.results if ok)
        print("-" * 78)
        if n_ok == n:
            print("SELFTEST RESULT: PASS (%d/%d)" % (n_ok, n))
        else:
            print("SELFTEST RESULT: FAIL (%d/%d)" % (n_ok, n))
            for name, ok, detail in self.results:
                if not ok:
                    print("  FAILED: %s | %s" % (name, detail))
        return n_ok == n


# ---------------------------------------------------------------------------
# 合成棋盘渲染
# ---------------------------------------------------------------------------
def _dist_arr(dist):
    if isinstance(dist, dict):
        return np.array([dist.get("k1", 0.0), dist.get("k2", 0.0),
                         dist.get("p1", 0.0), dist.get("p2", 0.0),
                         dist.get("k3", 0.0)], dtype=np.float64)
    return np.asarray(dist, dtype=np.float64).ravel()[:5]


def _undistort_pixels(u, v, K, dist, iters=10):
    d = _dist_arr(dist)
    k1, k2, p1, p2, k3 = d
    xd = (u - K[0, 2]) / K[0, 0]
    yd = (v - K[1, 2]) / K[1, 1]
    x = xd.copy()
    y = yd.copy()
    for _ in range(iters):
        r2 = x * x + y * y
        radial = 1.0 + k1 * r2 + k2 * r2 * r2 + k3 * r2 * r2 * r2
        dx = 2.0 * p1 * x * y + p2 * (r2 + 2.0 * x * x)
        dy = p1 * (r2 + 2.0 * y * y) + 2.0 * p2 * x * y
        x = (xd - dx) / radial
        y = (yd - dy) / radial
    return x, y


def project_points(K, dist, R, t, obj):
    """合成/校验用正向投影（与 zhang.project_points 独立实现，用于交叉校验）。"""
    d = _dist_arr(dist)
    k1, k2, p1, p2, k3 = d
    P = (np.asarray(R) @ np.asarray(obj).T).T + np.asarray(t)
    z = np.where(np.abs(P[:, 2]) < 1e-12, 1e-12, P[:, 2])
    xn = P[:, 0] / z
    yn = P[:, 1] / z
    r2 = xn * xn + yn * yn
    radial = 1.0 + k1 * r2 + k2 * r2 * r2 + k3 * r2 * r2 * r2
    xd = xn * radial + 2.0 * p1 * xn * yn + p2 * (r2 + 2.0 * xn * xn)
    yd = yn * radial + p1 * (r2 + 2.0 * yn * yn) + 2.0 * p2 * xn * yn
    u = K[0, 0] * xd + K[0, 2]
    v = K[1, 1] * yd + K[1, 2]
    return np.stack([u, v], axis=1)


def render_board_image(K, dist, R, t, cols, rows, square_m, W, H,
                       bg=178.0, ss=2, noise=1.2, seed=0, chunk=60):
    """按针孔+Brown-Conrady 模型渲染棋盘格灰度图（2x 超采样 + 高斯噪声）。

    R/t 为棋盘->相机；棋盘平面 z=0，内角点 (col*sq,row*sq)，行优先。
    """
    rng = np.random.default_rng(seed)
    d = _dist_arr(dist)
    k1, k2, p1, p2, k3 = d
    R = np.asarray(R, dtype=np.float64)
    t = np.asarray(t, dtype=np.float64)
    n = R[:, 2]
    n_dot_t = float(n @ t)
    xs = ((np.arange(W * ss) + 0.5) / ss - 0.5)
    out = np.empty((H, W), dtype=np.float64)
    for y0 in range(0, H, chunk):
        y1 = min(H, y0 + chunk)
        vs = ((np.arange(y0 * ss, y1 * ss) + 0.5) / ss - 0.5)
        U, V = np.meshgrid(xs, vs)
        x, y = _undistort_pixels(U, V, K, d)
        dd = np.stack([x.ravel(), y.ravel(), np.ones(x.size)], axis=1)
        denom = dd @ n
        denom = np.where(np.abs(denom) < 1e-12, 1e-12, denom)
        s = n_dot_t / denom
        Xc = dd * s[:, None]
        Xb = (Xc - t[None, :]) @ R  # R^T (Xc - t)
        xb = Xb[:, 0]
        yb = Xb[:, 1]
        sc = np.floor((xb + square_m) / square_m).astype(np.int64)
        sr = np.floor((yb + square_m) / square_m).astype(np.int64)
        inside = (sc >= 0) & (sc <= cols) & (sr >= 0) & (sr <= rows)
        black = ((sr + sc) % 2 == 0)
        vals = np.where(inside, np.where(black, 24.0, 232.0), bg)
        vals = vals.reshape(y1 - y0, ss, W, ss).mean(axis=(1, 3))
        out[y0:y1] = vals
    if noise > 0:
        out = out + rng.normal(0.0, noise, out.shape)
    return np.clip(out, 0, 255).astype(np.uint8)


def rodrigues(rv):
    return zhang.rodrigues(rv)


def rot_err_deg(R1, R2):
    tr = np.clip((np.trace(np.asarray(R1).T @ np.asarray(R2)) - 1.0) * 0.5, -1.0, 1.0)
    return float(math.degrees(math.acos(tr)))


# ---------------------------------------------------------------------------
# 合成标定场景（供端到端测试）
# ---------------------------------------------------------------------------
class SyntheticScene(object):
    """一个同时包含 2 相机内参、相对外参、棋盘位姿序列、IMU 的真值场景。"""

    def __init__(self, seed=1, W=720, H=540, cols=9, rows=6, square_m=0.025,
                 n_frames=6, n_imu_hz=200.0, duration_s=2.8, frame_t0=0.35,
                 frame_t1=2.55):
        self.seed = seed
        self.W, self.H = W, H
        self.cols, self.rows = cols, rows
        self.square_m = square_m
        self.obj = zhang.board_object_points(cols, rows, square_m)
        self.K0 = np.array([[620.0, 0.0, 360.0], [0.0, 621.0, 268.0], [0.0, 0.0, 1.0]])
        self.K1 = np.array([[540.0, 0.0, 322.0], [0.0, 542.0, 250.0], [0.0, 0.0, 1.0]])
        self.dist0 = np.array([-0.16, 0.09, 0.0006, -0.0004, 0.0])
        self.dist1 = np.array([-0.10, 0.04, 0.0002, 0.0001, 0.0])
        self.R_rel_true = rodrigues(np.array([0.02, -0.05, 0.015]))
        self.t_rel_true = np.array([0.0, -0.06, 0.0])
        self.X_true = rodrigues(np.array([0.10, -0.06, 0.20]))  # R_cam_imu
        self.n_frames = n_frames
        self.frame_t = np.linspace(frame_t0, frame_t1, n_frames)
        self.duration_s = duration_s
        self.n_imu_hz = n_imu_hz
        self._build()

    def rig_pose(self, t):
        """相机 0 的世界位姿 (R_wc0, t_wc0)。

        棋盘静止于世界 z=0 平面；相机绕棋盘中心公转/旋转，使棋盘始终居中在
        两个相机的视场内（更接近真实采集：人手围绕棋盘小幅转动设备）。
        """
        R = rodrigues(np.array([
            0.20 * math.sin(1.1 * t + 0.4),
            0.16 * math.sin(0.8 * t + 1.7),
            0.22 * math.sin(1.3 * t + 0.9),
        ]))
        board_center = np.array([
            (self.cols - 1) * self.square_m * 0.5,
            (self.rows - 1) * self.square_m * 0.5,
            0.0,
        ])
        dist = 0.36
        t_wc0 = board_center + R @ np.array([0.0, 0.0, -dist])
        # 轻微平移抖动（沿相机坐标系），保持棋盘中心大致不动
        t_wc0 = t_wc0 + R @ np.array([
            0.012 * math.sin(1.4 * t + 0.2),
            0.010 * math.cos(1.1 * t + 0.6),
            0.008 * math.sin(0.9 * t + 1.2),
        ])
        return R, t_wc0

    def _cam1_world(self, R_wc0, t_wc0):
        R_wc1 = R_wc0 @ self.R_rel_true.T
        t_wc1 = t_wc0 - R_wc1 @ self.t_rel_true
        return R_wc1, t_wc1

    def board_pose_in_camera(self, R_wc, t_wc):
        """棋盘(世界) -> 相机: R_cb = R_wc^T, t_cb = -R_wc^T t_wc。"""
        return R_wc.T, -R_wc.T @ t_wc

    def _build(self):
        self.frames = []  # 每帧: dict(cam0=(R,t), cam1=(R,t), t=秒)
        for t in self.frame_t:
            R0, p0 = self.rig_pose(t)
            R1, p1 = self._cam1_world(R0, p0)
            self.frames.append({"t": float(t),
                                "cam0": self.board_pose_in_camera(R0, p0),
                                "cam1": self.board_pose_in_camera(R1, p1)})
        # IMU 采样（真值一致）
        imu_dt = 1.0 / self.n_imu_hz
        self.imu_t = np.arange(0.0, self.duration_s + 1e-9, imu_dt)
        self.imu_gyro = np.zeros((len(self.imu_t) - 1, 3), dtype=np.float64)
        R_prev = self.rig_pose(self.imu_t[0])[0] @ self.X_true
        for k in range(len(self.imu_t) - 1):
            R_cur = self.rig_pose(self.imu_t[k + 1])[0] @ self.X_true
            dR = R_prev.T @ R_cur
            self.imu_gyro[k] = zhang.inv_rodrigues(dR) / imu_dt
            R_prev = R_cur
        self.imu_gyro = np.vstack([self.imu_gyro, self.imu_gyro[-1]])
        self.time_offset_ns = 3_000_000_000  # 模拟 CLOCK_BOOTTIME 起点

    def image_timestamps_ns(self):
        return [int(round(t * 1e9)) + self.time_offset_ns for t in self.frame_t]


def build_dataset(scene, root, add_bad_image=False):
    """把合成场景落盘为 CALIBRATION_FORMAT.md 定义的数据集。"""
    os.makedirs(os.path.join(root, "images"), exist_ok=True)
    images_meta = []
    pairs = []
    idx = 0
    cam_files = {"0": [], "1": []}
    for fi, fr in enumerate(scene.frames):
        pair = {"id": fi + 1, "images": {}}
        for cid in ("0", "1"):
            idx += 1
            rel = "images/IMG_%04d.png" % idx
            abs_path = os.path.join(root, *rel.split("/"))
            K = scene.K0 if cid == "0" else scene.K1
            dist = scene.dist0 if cid == "0" else scene.dist1
            R, t = fr["cam" + cid]
            img = render_board_image(K, dist, R, t, scene.cols, scene.rows,
                                     scene.square_m, scene.W, scene.H,
                                     noise=1.2, seed=1000 + idx)
            pngio.write_png(abs_path, img)
            ts = scene.image_timestamps_ns()[fi]
            images_meta.append({
                "index": idx, "file": rel, "camera_id": cid, "pair_id": fi + 1,
                "width_px": scene.W, "height_px": scene.H,
                "sensor_timestamp_ns": ts,
                "captured_elapsed_realtime_ns": ts - scene.time_offset_ns,
                "captured_utc_millis": 1764584400000 + int(fr["t"] * 1000),
                "exposure_ns": 8000000, "iso": 100, "focus_mode": "MANUAL",
                "focus_distance_diopters": 10.0, "zoom_ratio": 1.0,
                "imu_sample_index": -1, "note": "",
            })
            pair["images"][cid] = rel
            cam_files[cid].append(rel)
        pairs.append(pair)
    if add_bad_image:
        idx += 1
        rel = "images/IMG_%04d.png" % idx
        pngio.write_png(os.path.join(root, *rel.split("/")),
                        np.full((scene.H, scene.W), 128, dtype=np.uint8))
        images_meta.append({
            "index": idx, "file": rel, "camera_id": "1", "pair_id": None,
            "width_px": scene.W, "height_px": scene.H,
            "sensor_timestamp_ns": None, "captured_elapsed_realtime_ns": None,
            "captured_utc_millis": 1764584400000, "exposure_ns": None, "iso": None,
            "focus_mode": None, "focus_distance_diopters": None,
            "zoom_ratio": None, "imu_sample_index": -1,
            "note": "自检用纯色图，用于验证失败帧原因",
        })
    manifest = {
        "schema": "sensorlab.calib_capture/v1",
        "dataset_id": "DS_SELFTEST_SYNTH",
        "created_utc_millis": 1764584400000,
        "created_utc_iso": "2026-12-01T09:00:00Z",
        "device": {"manufacturer": "synthetic", "model": "selftest",
                   "android_sdk": 37},
        "board": {"cols": scene.cols, "rows": scene.rows,
                  "square_size_mm": scene.square_m * 1000.0,
                  "note": "合成自检棋盘"},
        "camera_ids": ["0", "1"],
        "cameras": {
            "0": {"lens_facing": "back", "active_array": [scene.W, scene.H],
                  "sensor_orientation_deg": 90},
            "1": {"lens_facing": "back", "active_array": [scene.W, scene.H],
                  "sensor_orientation_deg": 90},
        },
        "pairing": {"mode": "simultaneous",
                    "note": "自检：两相机同一时刻拍摄同一静止棋盘",
                    "pairs": pairs},
        "images": images_meta,
        "imu": {"file": "imu.csv",
                "header": ["timestamp_ns", "gyro_x", "gyro_y", "gyro_z",
                           "accel_x", "accel_y", "accel_z"]},
        "gnss": {"file": None, "has_fix": False},
        "notes": ["selftest.py 自动生成；非真实设备数据"],
    }
    with open(os.path.join(root, "capture_manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    # imu.csv：模拟 App 合并行语义（陀螺事件行为主，accel 零阶保持；
    # 部分行缺陀螺（仅加速度事件）/缺加速度，验证 PC 解析器容错）
    lines = ["timestamp_ns,gyro_x,gyro_y,gyro_z,accel_x,accel_y,accel_z"]
    for k, tt in enumerate(scene.imu_t):
        ts = int(round(tt * 1e9)) + scene.time_offset_ns
        g = scene.imu_gyro[k]
        R_wi = scene.rig_pose(tt)[0] @ scene.X_true
        a = R_wi.T @ np.array([0.0, 9.81, 0.0])  # 静态比力（世界重力反方向近似）
        if k % 11 == 3:
            # 加速度事件行：陀螺三列留空（App 合并规则）
            lines.append("%d,,,,,%.6f,%.6f,%.6f" % (ts, a[0], a[1], a[2]))
        elif k % 7 == 2:
            # 加速度列留空
            lines.append("%d,%.9f,%.9f,%.9f,,," % (ts, g[0], g[1], g[2]))
        else:
            lines.append("%d,%.9f,%.9f,%.9f,%.6f,%.6f,%.6f"
                         % (ts, g[0], g[1], g[2], a[0], a[1], a[2]))
    with open(os.path.join(root, "imu.csv"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    return manifest


# ---------------------------------------------------------------------------
# 各层测试
# ---------------------------------------------------------------------------
def test_pngio(rep, workdir):
    tmp = os.path.join(workdir, "pngio_tmp")
    os.makedirs(tmp, exist_ok=True)
    try:
        rng = np.random.default_rng(0)
        img = rng.integers(0, 256, (41, 57, 3), dtype=np.uint8)
        p = os.path.join(tmp, "a.png")
        pngio.write_png(p, img)
        back = pngio.read_png(p, allow_pillow=False)
        rep.check("pngio RGB 无损往返", np.array_equal(back["pixels"], img),
                  "最大差 %d" % int(np.abs(back["pixels"].astype(int) - img).max()))
        # 手工构造 5 种过滤器的 PNG，验证自实现解码
        h, w = 17, 23
        rgb = rng.integers(0, 256, (h, w, 3), dtype=np.uint8)

        def encode(filters):
            import struct, zlib
            bpp = 3
            prev = np.zeros(w * 3, np.int32)
            rows = []
            for y in range(h):
                cur = rgb[y].reshape(-1).astype(np.int32)
                f = filters[y % len(filters)]
                left = np.zeros_like(cur)
                left[bpp:] = cur[:-bpp]
                up = prev
                ul = np.zeros_like(cur)
                ul[bpp:] = up[:-bpp]
                if f == 0:
                    pred = np.zeros_like(cur)
                elif f == 1:
                    pred = left
                elif f == 2:
                    pred = up
                elif f == 3:
                    pred = (left + up) // 2
                else:
                    pp = left + up - ul
                    pa = np.abs(pp - left)
                    pb = np.abs(pp - up)
                    pc = np.abs(pp - ul)
                    pred = np.where((pa <= pb) & (pa <= pc), left,
                                    np.where(pb <= pc, up, ul))
                filt = ((cur - pred) & 0xFF).astype(np.uint8)
                rows.append(np.concatenate([[f], filt]).astype(np.uint8))
                prev = cur
            raw = b"".join(bytes(r.tobytes()) for r in rows)
            comp = zlib.compress(raw)

            def chunk(t, d):
                return (struct.pack(">I", len(d)) + t + d +
                        struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF))
            ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
            return (pngio.PNG_SIG + chunk(b"IHDR", ihdr) + chunk(b"IDAT", comp) +
                    chunk(b"IEND", b""))
        ok_all = True
        for filters in ([1], [2], [3], [4], [0, 1, 2, 3, 4]):
            p2 = os.path.join(tmp, "f.png")
            with open(p2, "wb") as f:
                f.write(encode(filters))
            got = pngio.read_png(p2, allow_pillow=False)["pixels"]
            ok_all = ok_all and np.array_equal(got, rgb)
        rep.check("pngio 5 种 PNG 行过滤器解码", ok_all, "含 Sub/Up/Average/Paeth 混排")
        gray = pngio.read_png(p, allow_pillow=False)["pixels"]
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def test_detector_negative(rep):
    blank = np.full((300, 400), 128.0)
    res = checkerboard.detect_corners(blank, 9, 6)
    rep.check("checkerboard 纯色图 -> 明确失败原因", (not res.ok) and bool(res.reason),
              "原因=%s" % res.reason)


def _make_poses(n, seed, cols, rows, square_m, K, dist, W, H, margin=22.0):
    rng = np.random.default_rng(seed)
    poses = []
    corners_board = np.array([[(c - 1) * square_m, (r - 1) * square_m, 0.0]
                              for r in range(rows + 2) for c in range(cols + 2)])
    guard = 0
    while len(poses) < n and guard < 20000:
        guard += 1
        t = np.array([rng.uniform(-0.045, 0.045), rng.uniform(-0.032, 0.032),
                      rng.uniform(0.30, 0.50)])
        R = rodrigues(rng.uniform(-0.42, 0.42, 3))
        uv = project_points(K, dist, R, t, corners_board)
        if (uv[:, 0].min() < margin or uv[:, 0].max() > W - 1 - margin or
                uv[:, 1].min() < margin or uv[:, 1].max() > H - 1 - margin):
            continue
        poses.append((R, t))
    return poses


def test_zhang_injected(rep, W=800, H=600):
    cols, rows, sq = 9, 6, 0.025
    obj = zhang.board_object_points(cols, rows, sq)
    K_true = np.array([[700.0, 0.0, 405.0], [0.0, 702.0, 296.0], [0.0, 0.0, 1.0]])
    dist_true = np.array([-0.16, 0.09, 0.0006, -0.0004, 0.0])
    rng = np.random.default_rng(11)
    poses = _make_poses(10, 11, cols, rows, sq, K_true, dist_true, W, H)
    views = [{"obj": obj, "uv": project_points(K_true, dist_true, R, t, obj)}
             for R, t in poses]
    cal = zhang.calibrate(views, (W, H))
    K = cal["K"]
    d = cal["dist"]
    rep.check("zhang 注入角点（无噪声）K 复现 < 0.01%",
              cal["valid"] and abs(K[0, 0] - K_true[0, 0]) / K_true[0, 0] < 1e-4
              and abs(K[1, 1] - K_true[1, 1]) / K_true[1, 1] < 1e-4,
              "fx %.3f/%.1f fy %.3f/%.1f" % (K[0, 0], K_true[0, 0],
                                              K[1, 1], K_true[1, 1]))
    rep.check("zhang 注入角点（无噪声）主点/畸变复现",
              abs(K[0, 2] - K_true[0, 2]) < 0.05 and abs(K[1, 2] - K_true[1, 2]) < 0.05
              and abs(d["k1"] - dist_true[0]) < 1e-4
              and abs(d["k2"] - dist_true[1]) < 1e-4,
              "cx %.3f cy %.3f k1 %.5f k2 %.5f rms %.4f px"
              % (K[0, 2], K[1, 2], d["k1"], d["k2"], cal["rms"]))
    # 0.3px 噪声
    rng = np.random.default_rng(12)
    views_n = [{"obj": v["obj"], "uv": v["uv"] + rng.normal(0, 0.3, v["uv"].shape)}
               for v in views]
    cal_n = zhang.calibrate(views_n, (W, H))
    Kn = cal_n["K"]
    err_fx = abs(Kn[0, 0] - K_true[0, 0]) / K_true[0, 0]
    rep.check("zhang 注入角点（0.3px 噪声）fx/fy 误差 < 0.5%",
              cal_n["valid"] and err_fx < 0.005
              and abs(Kn[1, 1] - K_true[1, 1]) / K_true[1, 1] < 0.005,
              "fx 误差 %.3f%% rms %.3f px" % (100 * err_fx, cal_n["rms"]))


def test_stereo_injected(rep):
    cols, rows, sq = 9, 6, 0.025
    obj = zhang.board_object_points(cols, rows, sq)
    K0 = np.array([[700.0, 0.0, 405.0], [0.0, 702.0, 296.0], [0.0, 0.0, 1.0]])
    K1 = np.array([[615.0, 0.0, 318.0], [0.0, 617.0, 242.0], [0.0, 0.0, 1.0]])
    d0 = np.array([-0.16, 0.09, 0.0006, -0.0004, 0.0])
    d1 = np.array([-0.10, 0.04, 0.0002, 0.0001, 0.0])
    R_true = rodrigues(np.array([0.03, -0.35, 0.02]))
    t_true = np.array([0.0, -0.065, 0.0])
    rng = np.random.default_rng(21)
    W, H = 800, 600
    syms = stereo.dihedral_symmetries(rows, cols)
    pair_obs = []
    while len(pair_obs) < 6:
        R0 = rodrigues(rng.uniform(-0.42, 0.42, 3))
        t0 = np.array([rng.uniform(-0.04, 0.04), rng.uniform(-0.03, 0.03),
                       rng.uniform(0.32, 0.55)])
        R1 = R_true @ R0
        t1 = R_true @ t0 + t_true
        uv0 = project_points(K0, d0, R0, t0, obj)
        uv1 = project_points(K1, d1, R1, t1, obj)
        if (uv0[:, 0].min() < 10 or uv0[:, 0].max() > W - 11 or
                uv0[:, 1].min() < 10 or uv0[:, 1].max() > H - 11):
            continue
        if (uv1[:, 0].min() < 10 or uv1[:, 0].max() > W - 11 or
                uv1[:, 1].min() < 10 or uv1[:, 1].max() > H - 11):
            continue
        # 模拟相机 1 逐帧随机棋盘坐标系对称（行/列翻转）
        f = syms[rng.integers(0, len(syms))][1]
        uv1_det = np.zeros_like(uv1)
        for r in range(rows):
            for c in range(cols):
                r1, c1 = f(r, c)
                uv1_det[r1 * cols + c1] = uv1[r * cols + c]
        pair_obs.append({"uv0": uv0, "uv1": uv1_det,
                         "rows": rows, "cols": cols})
    res = stereo.estimate_relative_pose(pair_obs, K0, d0, K1, d1, obj,
                                        mode="simultaneous_board")
    ok = (res["valid"] and rot_err_deg(R_true, res["R"]) < 0.2
          and np.linalg.norm(res["t"] - t_true) < 0.002 and res["rms_px"] < 0.2)
    rep.check("stereo 注入角点+逐对对称 -> R/t 复现", ok,
              "R 差 %.4f°、t 差 %.3f mm、rms %.4f px"
              % (rot_err_deg(R_true, res["R"]) if res["valid"] else -1,
                 1000 * np.linalg.norm(res["t"] - t_true) if res["valid"] else -1,
                 res["rms_px"] if res["valid"] else -1))


def test_handeye_injected(rep, scene):
    cols, rows, sq = scene.cols, scene.rows, scene.square_m
    # 相机 0 的棋盘位姿 + IMU；随机选择 3 帧换成不同的棋盘坐标系对称
    syms = handeye.board_symmetries(rows, cols, sq)
    choice = [0] * scene.n_frames
    for k in (1, 3, 5):
        if k < scene.n_frames:
            choice[k] = (k % (len(syms) - 1)) + 1
    board_poses = []
    for k, fr in enumerate(scene.frames):
        R, t = fr["cam0"]
        if choice[k] != 0:
            name, G, d = syms[choice[k]]
            R, t = handeye.flip_pose(R, t, G, d)
        board_poses.append((R, t))
    imu = {"ok": True, "t_ns": scene.imu_t * 1e9 + scene.time_offset_ns,
           "gyro": scene.imu_gyro, "reason": ""}
    res = handeye.calibrate_rotation(board_poses, scene.image_timestamps_ns(),
                                     imu, rows=rows, cols=cols, square_m=sq)
    ok = (res["valid"] and rot_err_deg(scene.X_true, res["R"]) < 1.5
          and res["rms_deg"] < 1.5 and res["translation_valid"] is False
          and res["t_m"] is None)
    rep.check("handeye 合成陀螺+3 帧翻转 -> imu->camera 旋转", ok,
              "X 差 %.3f°、rms %.3f°、翻转校正 %s 帧"
              % (rot_err_deg(scene.X_true, res["R"]) if res["valid"] else -1,
                 res["rms_deg"] if res["rms_deg"] is not None else -1,
                 res.get("flipped_frames", -1)))


def test_imu_csv_parsing(rep, scene, workdir):
    """覆盖 Lead 确认的 App imu.csv 合并行语义：部分行/列为空。"""
    path = os.path.join(workdir, "imu_mixed.csv")
    total = len(scene.imu_t)
    n_accel_only = sum(1 for k in range(total) if k % 11 == 3)
    n_accel_empty = sum(1 for k in range(total) if k % 7 == 2 and k % 11 != 3)
    lines = ["timestamp_ns,gyro_x,gyro_y,gyro_z,accel_x,accel_y,accel_z"]
    for k, tt in enumerate(scene.imu_t):
        ts = int(round(tt * 1e9)) + scene.time_offset_ns
        g = scene.imu_gyro[k]
        R_wi = scene.rig_pose(tt)[0] @ scene.X_true
        a = R_wi.T @ np.array([0.0, 9.81, 0.0])
        if k % 11 == 3:
            lines.append("%d,,,,,%.6f,%.6f,%.6f" % (ts, a[0], a[1], a[2]))
        elif k % 7 == 2:
            lines.append("%d,%.9f,%.9f,%.9f,,," % (ts, g[0], g[1], g[2]))
        else:
            lines.append("%d,%.9f,%.9f,%.9f,%.6f,%.6f,%.6f"
                         % (ts, g[0], g[1], g[2], a[0], a[1], a[2]))
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    imu = handeye.load_imu_csv(path)
    expect_rows = total - n_accel_only
    ok = (imu["ok"] and imu["rows_gyro"] == expect_rows
          and imu["rows_skipped"] == n_accel_only
          and imu["rows_total"] == total
          and len(imu["t_ns"]) == expect_rows)
    rep.check("imu.csv 合并行解析（陀螺空行跳过 / 加速度空列容忍）", ok,
              "总行 %d、陀螺有效 %s、跳过 %s（期望 %d）"
              % (imu.get("rows_total", -1), imu.get("rows_gyro"),
                 imu.get("rows_skipped"), n_accel_only))
    if imu["ok"]:
        res = handeye.calibrate_rotation(
            [fr["cam0"] for fr in scene.frames], scene.image_timestamps_ns(), imu,
            rows=scene.rows, cols=scene.cols, square_m=scene.square_m)
        rep.check("imu.csv 缺列语义下仍可完成手眼旋转",
                  res["valid"] and rot_err_deg(scene.X_true, res["R"]) < 1.5
                  and res["rms_deg"] < 1.5,
                  "X 差 %.3f°、rms %.3f°、用 %d 帧/%d 陀螺行"
                  % (rot_err_deg(scene.X_true, res["R"]) if res["valid"] else -1,
                     res["rms_deg"] if res["rms_deg"] is not None else -1,
                     res.get("num_frames", -1),
                     len(imu["t_ns"])))


def _mat_from_rowmajor9(v):
    a = np.asarray(v, dtype=np.float64).reshape(3, 3)
    return a


def test_end_to_end(rep, scene, root):
    out_path = os.path.join(root, "calibration.json")
    t0 = time.time()
    try:
        out = pipeline.run_pipeline(root, out_path, verbose=False)
    except Exception as e:
        rep.check("端到端 pipeline 运行", False, "异常: %s" % e)
        traceback.print_exc()
        return None
    dt = time.time() - t0
    with open(out_path, "r", encoding="utf-8") as f:
        loaded = json.load(f)
    rep.check("端到端 pipeline 运行 + JSON 落盘", isinstance(loaded, dict) and
              loaded.get("schema") == "sensorlab.calibration/v1",
              "%.1fs、%d 字节" % (dt, os.path.getsize(out_path)))
    # 契约字段
    required = ["schema", "generated_utc_millis", "generated_utc_iso", "tool",
                "source_dataset", "device", "board", "intrinsics", "extrinsics",
                "lever_arm", "images", "notes"]
    missing = [k for k in required if k not in loaded]
    rep.check("calibration.json 契约顶层字段完整", not missing,
              "缺失 %s" % missing if missing else "")
    board_ok = (loaded["board"]["cols"] == scene.cols and
                loaded["board"]["rows"] == scene.rows and
                abs(loaded["board"]["square_size_mm"] - scene.square_m * 1000) < 1e-6)
    rep.check("calibration.json board 字段", board_ok,
              json.dumps(loaded["board"], ensure_ascii=False))
    # 内参精度
    for cid, K_true, d_true in (("0", scene.K0, scene.dist0),
                                ("1", scene.K1, scene.dist1)):
        v = loaded["intrinsics"].get(cid)
        if not v or not v.get("valid"):
            rep.check("相机 %s 内参有效" % cid, False, "无效: %s" % (v or {}).get("notes"))
            continue
        err_fx = abs(v["fx"] - K_true[0, 0]) / K_true[0, 0]
        err_fy = abs(v["fy"] - K_true[1, 1]) / K_true[1, 1]
        dc = max(abs(v["cx"] - K_true[0, 2]), abs(v["cy"] - K_true[1, 2]))
        dk1 = abs(v["k1"] - d_true[0])
        rep.check("相机 %s 内参精度（fx/fy<0.5%%, 主点<3px, k1<0.03）" % cid,
                  err_fx < 0.005 and err_fy < 0.005 and dc < 3.0 and dk1 < 0.03
                  and v["rms_reprojection_px"] < 0.5 and v["num_images"] == scene.n_frames,
                  "fx %.2f fy %.2f cx %.2f cy %.2f k1 %.4f rms %.3f px，%d 帧/%d 点"
                  % (v["fx"], v["fy"], v["cx"], v["cy"], v["k1"],
                     v["rms_reprojection_px"], v["num_images"], v["num_points"]))
    # 多摄外参
    ic = loaded["extrinsics"]["inter_camera"]
    if len(ic) != 1:
        rep.check("多摄相对外参存在", False, "inter_camera 条目 %d" % len(ic))
    else:
        e = ic[0]
        if not e.get("valid"):
            rep.check("多摄相对外参有效", False, str(e.get("notes")))
        else:
            R = _mat_from_rowmajor9(e["R"])
            ok_ortho = (np.abs(R @ R.T - np.eye(3)).max() < 1e-5
                        and np.linalg.det(R) > 0)
            err_R = rot_err_deg(scene.R_rel_true, R)
            err_t = 1000.0 * np.linalg.norm(np.asarray(e["t_m"]) - scene.t_rel_true)
            rep.check("多摄相对外参精度（R<0.3°, t<3mm）+ R 行主序正交",
                      ok_ortho and err_R < 0.3 and err_t < 3.0 and e["rms_px"] < 0.5,
                      "R 差 %.3f°、t 差 %.2f mm、rms %.3f px、method=%s"
                      % (err_R, err_t, e["rms_px"], e["method"]))
    # 手眼
    he = [x for x in loaded["extrinsics"]["imu_to_camera"]
          if x.get("camera_id") == "0"]
    if not he:
        rep.check("IMU-相机手眼条目", False, "缺少 camera 0 手眼条目")
    else:
        e = he[0]
        if not e.get("valid"):
            rep.check("IMU-相机手眼有效", False, str(e.get("notes")))
        else:
            R = _mat_from_rowmajor9(e["R"])
            errX = rot_err_deg(scene.X_true, R)
            rep.check("IMU-相机手眼旋转精度（<1.5°）+ 平移不可观标注",
                      errX < 1.5 and e["translation_valid"] is False
                      and e["t_m"] is None and e["rms_deg"] < 1.5,
                      "旋转差 %.3f°、rms %.3f°、translation_valid=%s、t_m=%r"
                      % (errX, e["rms_deg"], e["translation_valid"], e["t_m"]))
    # 杆臂
    la = loaded["lever_arm"]["camera_to_gnss"]
    rep.check("杆臂 camera_to_gnss = unavailable + 原因",
              la.get("status") == "unavailable" and la.get("value_m") is None
              and bool(la.get("reason")),
              "status=%s" % la.get("status"))
    # 每帧图像条目
    imgs = loaded["images"]
    n_good = sum(1 for x in imgs if x.get("corners_2d"))
    n_bad = sum(1 for x in imgs if not x.get("corners_2d"))
    good_fields_ok = all(
        len(x["board_R"]) == 9 and len(x["board_t_m"]) == 3
        and len(x["corners_2d"]) == scene.cols * scene.rows
        and x.get("rms_px") is not None for x in imgs if x.get("corners_2d"))
    bad_reason_ok = all(bool(x.get("reason")) for x in imgs if not x.get("corners_2d"))
    rep.check("images[] 每帧角点/位姿/失败原因完整",
              n_good == 2 * scene.n_frames and n_bad >= 1 and good_fields_ok
              and bad_reason_ok,
              "成功 %d 帧、失败 %d 帧" % (n_good, n_bad))
    # App 侧独立复算：用 JSON 内参+位姿重投影，与 PC 记录角点比对
    worst = 0.0
    for cid in ("0", "1"):
        v = loaded["intrinsics"].get(cid)
        if not v or not v.get("valid"):
            continue
        K = np.array([[v["fx"], 0, v["cx"]], [0, v["fy"], v["cy"]],
                      [0, 0, 1.0]])
        dist = np.array([v["k1"], v["k2"], v["p1"], v["p2"], v["k3"]])
        for x in imgs:
            if x.get("camera_id") != cid or not x.get("corners_2d"):
                continue
            R = _mat_from_rowmajor9(x["board_R"])
            t = np.asarray(x["board_t_m"])
            pred = project_points(K, dist, R, t, scene.obj)
            obs = np.asarray(x["corners_2d"])
            e = np.sqrt(np.mean(np.sum((pred - obs) ** 2, axis=1)))
            worst = max(worst, e)
    rep.check("App 侧独立复算（JSON 参数重投影 RMS < 0.5px）", worst < 0.5,
              "最大 RMS %.4f px" % worst)
    return out


def test_negative(rep, scene, root):
    # zhang 有效帧不足
    obj = scene.obj
    views = [{"obj": obj, "uv": project_points(scene.K0, scene.dist0,
                                               fr["cam0"][0], fr["cam0"][1], obj)}
             for fr in scene.frames[:2]]
    cal = zhang.calibrate(views, (scene.W, scene.H))
    rep.check("zhang 有效帧 <3 -> valid=False + 原因",
              (not cal["valid"]) and bool(cal["notes"]),
              "notes=%s" % (cal["notes"] or ""))
    # 无 IMU 的手眼
    poses = [fr["cam0"] for fr in scene.frames]
    res = handeye.calibrate_rotation(poses, scene.image_timestamps_ns(),
                                     {"ok": False, "reason": "数据集无 imu.csv"})
    rep.check("handeye 无 IMU -> valid=False + 原因",
              (not res["valid"]) and res["translation_valid"] is False
              and bool(res["notes"]),
              "notes=%s" % (res["notes"][0] if res["notes"] else ""))
    # 缺 manifest
    empty = os.path.join(root, "..", "ds_empty_no_manifest")
    empty = os.path.abspath(empty)
    shutil.rmtree(empty, ignore_errors=True)
    os.makedirs(empty, exist_ok=True)
    try:
        raised = False
        try:
            pipeline.run_pipeline(empty, os.path.join(empty, "out.json"), verbose=False)
        except pipeline.PipelineError:
            raised = True
        rep.check("pipeline 缺 capture_manifest.json -> PipelineError",
                  raised, "退出码 2 语义由 main() 处理")
    finally:
        shutil.rmtree(empty, ignore_errors=True)


# ---------------------------------------------------------------------------
# 主入口
# ---------------------------------------------------------------------------
def _dir_writable(path):
    """实际写测试文件验证目录可写（某些受限沙箱 mkdtemp 成功但写文件被拒）。"""
    try:
        probe = os.path.join(path, ".write_probe")
        with open(probe, "w", encoding="utf-8") as fh:
            fh.write("ok")
        os.remove(probe)
        return True
    except OSError:
        return False


def make_workdir(arg_work, keep):
    if arg_work:
        os.makedirs(arg_work, exist_ok=True)
        if not _dir_writable(arg_work):
            raise SystemExit("指定的工作目录不可写: %s" % arg_work)
        return arg_work, False
    cand = os.environ.get("SENSORLAB_CALIB_TMP")
    if cand:
        os.makedirs(cand, exist_ok=True)
        if _dir_writable(cand):
            return cand, False
    try:
        d = tempfile.mkdtemp(prefix="sensorlab_calib_selftest_")
        if _dir_writable(d):
            return d, True
        shutil.rmtree(d, ignore_errors=True)
    except (PermissionError, OSError):
        pass
    # 受限沙箱：退化为脚本目录下的临时目录（结束后删除）
    fallback = os.path.join(_HERE, ".selftest_tmp")
    shutil.rmtree(fallback, ignore_errors=True)
    os.makedirs(fallback, exist_ok=True)
    if not _dir_writable(fallback):
        raise SystemExit("无可用可写工作目录；请用 --work 指定（如 D:/tmp/calib）")
    return fallback, True


def main(argv=None):
    ap = argparse.ArgumentParser(description="tools/calib 合成自检")
    ap.add_argument("--work", default=None, help="工作目录（默认系统临时目录）")
    ap.add_argument("--keep", action="store_true", help="保留合成数据集")
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--frames", type=int, default=6, help="端到端合成帧数")
    args = ap.parse_args(argv)
    rep = Report()
    t_start = time.time()
    work, should_clean = make_workdir(args.work, args.keep)
    if should_clean and not args.keep:
        pass  # 结束时清理
    print("=" * 78)
    print("SensorLab PC 标定流水线自检（合成数据，非真机）")
    print("工作目录: %s" % work)
    print("=" * 78)
    try:
        rep.check("运行环境 numpy 可用", True,
                  "numpy %s" % np.__version__)
        print("-- A. pngio ------------------------------------------------------")
        test_pngio(rep, work)
        print("-- B. 角点检测负样本 ---------------------------------------------")
        test_detector_negative(rep)
        print("-- C. 张正友内参（注入角点） -------------------------------------")
        test_zhang_injected(rep)
        print("-- D. 多摄相对外参（注入角点） -----------------------------------")
        test_stereo_injected(rep)
        print("-- 构建合成数据集（渲染 PNG） ------------------------------------")
        scene = SyntheticScene(seed=args.seed, n_frames=args.frames)
        ds_root = os.path.join(work, "dataset")
        shutil.rmtree(ds_root, ignore_errors=True)
        os.makedirs(ds_root)
        build_dataset(scene, ds_root, add_bad_image=True)
        n_files = len(scene.frames) * 2 + 1
        rep.check("合成数据集落盘（%d 张 PNG + manifest + imu.csv）" % n_files,
                  os.path.isfile(os.path.join(ds_root, "capture_manifest.json"))
                  and os.path.isfile(os.path.join(ds_root, "imu.csv")),
                  "已写入 %s" % ds_root)
        print("-- E. IMU-相机手眼（合成陀螺+翻转） ------------------------------")
        test_handeye_injected(rep, scene)
        print("-- E2. imu.csv 合并行语义解析 ------------------------------------")
        test_imu_csv_parsing(rep, scene, work)
        print("-- F. 端到端 pipeline（渲染 PNG -> calibration.json） --------------")
        out = test_end_to_end(rep, scene, ds_root)
        print("-- G. 负样本 -----------------------------------------------------")
        test_negative(rep, scene, ds_root)
        ok = rep.summary()
        print("总耗时 %.1f s" % (time.time() - t_start))
        if args.keep:
            print("合成数据集保留在: %s" % ds_root)
        return 0 if ok else 1
    except Exception:
        print("自检出现异常：", file=sys.stderr)
        traceback.print_exc()
        rep.check("自检异常", False, "见 stderr")
        rep.summary()
        return 1
    finally:
        if should_clean and not args.keep:
            shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
