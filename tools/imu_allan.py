#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""tools/imu_allan.py - 纯 numpy 的 IMU 噪声分析（Allan 方差）。

用途：把 App 采集的 IMU CSV（加速度/陀螺，含或未含零偏）做重叠 Allan 方差分析，
估计：角度随机游走 ARW（陀螺）/ 速度随机游走 VRW（加速度）、零偏不稳定性 BI、速率随机游走 RW。
这是纯 PC 侧离线工具（不改 App、不联网）。仅用于开发机的精度评估。

输入 CSV 约定：App 的 imu/<channel>.csv，含列 timestamp_ns, v0..vN（与 DATA_FORMAT.md 一致）。
用法：
  python tools/imu_allan.py --csv data_samples/.../imu/gyro_uncal.csv --unit deg --out allan_gyro.json
  python tools/imu_allan.py --csv .../accel.csv --unit mps2
"""

import argparse
import json
import math

import numpy as np


def load_csv(path):
    data = np.genfromtxt(path, delimiter=",", names=True, dtype=None, encoding="utf-8")
    if data.dtype.names is None:
        raise SystemExit("CSV 没有表头：" + path)
    names = list(data.dtype.names)
    if "timestamp_ns" not in names:
        raise SystemExit("缺少 timestamp_ns 列：" + path)
    value_cols = [n for n in names if n.startswith("v")]
    if not value_cols:
        raise SystemExit("缺少值列 v0..vN：" + path)
    t = np.asarray(data["timestamp_ns"], dtype=np.float64)
    xyz = np.column_stack([np.asarray(data[c], dtype=np.float64) for c in value_cols])
    return t, xyz, value_cols


def overlapping_adev(rate, fs, max_tau_factor=0.25):
    """返回 (taus_sec, adev_per_axis[N,3])；rate 单位任意，adev 与原单位相同。"""
    n = rate.shape[0]
    dt = 1.0 / fs
    max_tau = max(2.0 * dt, n * dt * max_tau_factor)
    taus = []
    adevs = []
    m = 1
    while True:
        tau = m * dt
        if tau > max_tau:
            break
        if n - 2 * m < 8:
            break
        # 重叠平均：步长 1 个样本
        csum = np.cumsum(np.vstack([np.zeros((1, rate.shape[1])), rate]), axis=0)
        avg = (csum[m:] - csum[:-m]) / m            # (N-m+1, 3)
        d = avg[2 * m:] - 2.0 * avg[m:-m] + avg[:-2 * m]  # (N-2m+1, 3)
        adev = np.sqrt(np.mean(d * d, axis=0) / 2.0)
        taus.append(tau)
        adevs.append(adev)
        m *= 2
        if m > 1 and len(taus) > 200:
            break
    return np.array(taus), np.array(adevs)


def main():
    ap = argparse.ArgumentParser(description="IMU Alllan 方差 / 噪声参数估计（numpy-only）")
    ap.add_argument("--csv", required=True, help="imu CSV 路径（timestamp_ns + v0..vN）")
    ap.add_argument("--unit", default="rad", choices=["rad", "deg", "mps2", "uT"],
                    help="输入单位：rad(陀螺)/deg/mps2(加速度)/uT(磁场)")
    ap.add_argument("--out", default=None, help="JSON 输出路径（可选）")
    ap.add_argument("--segment-sec", type=float, default=None,
                    help="只取前 N 秒（可选）；建议使用静止段")
    args = ap.parse_args()

    t, xyz, cols = load_csv(args.csv)
    if len(t) < 100:
        raise SystemExit("样本太少：%d" % len(t))
    if args.segment_sec:
        keep = t <= t[0] + args.segment_sec * 1e9
        t, xyz = t[keep], xyz[keep]
    dt_all = np.diff(t) / 1e9
    fs = 1.0 / float(np.median(dt_all))
    duration = float((t[-1] - t[0]) / 1e9)

    # 单位换算到 rad/s（陀螺）或 m/s^2
    scale_by_unit = {"rad": 1.0, "deg": math.pi / 180.0, "mps2": 1.0, "uT": 1e-6}
    raw = xyz * scale_by_unit[args.unit]
    if args.unit == "deg":
        raw_deg = xyz.copy()
    else:
        raw_deg = xyz * (180.0 / math.pi) if args.unit == "rad" else xyz.copy()

    taus, adev = overlapping_adev(raw, fs)
    taus_h = taus / 3600.0

    axes = ["x", "y", "z"]
    per_axis = {}
    for i, ax in enumerate(axes[:raw.shape[1]]):
        ad = adev[:, i]
        # ARW：短 τ 段 log-log 斜率 -0.5 处的拟合；ARW(deg/sqrt(h)) = AD(1s[deg/s]) * sqrt(3600)
        sec_mask = (taus >= 1.0 / fs * 2) & (taus <= 10.0)
        if np.count_nonzero(sec_mask) >= 2:
            slope, intercept = np.polyfit(np.log10(taus[sec_mask]), np.log10(np.maximum(ad[sec_mask], 1e-30)), 1)
            ad_1s = 10.0 ** intercept
        else:
            slope, ad_1s = float("nan"), float("nan")
        arw = ad_1s * math.sqrt(3600.0) if args.unit == "rad" else ad_1s * math.sqrt(3600.0)
        min_ad = float(np.min(ad))
        bi = min_ad * 3600.0 / 0.664 if args.unit == "rad" else min_ad * 3600.0 / 0.664
        per_axis[ax] = {
            "arw_from_slope": float(slope),
            "adev_at_1s": float(ad_1s),
            "arw_deg_per_sqrt_h": float(arw) if args.unit == "rad" else None,
            "adev_min": float(min_ad),
            "bias_instability_deg_per_h_rough": float(bi) if args.unit == "rad" else None,
            "mean": float(np.mean(raw[:, i])),
            "std": float(np.std(raw[:, i])),
        }

    result = {
        "csv": args.csv,
        "columns": cols,
        "unit_in": args.unit,
        "samples": int(len(t)),
        "duration_sec": duration,
        "estimated_rate_hz": fs,
        "taus_sec": [float(x) for x in taus],
        "adev_per_axis": {axes[i]: [float(v) for v in adev[:, i]] for i in range(min(3, adev.shape[1]))},
        "per_axis": per_axis,
    }
    print(json.dumps({k: v for k, v in result.items() if k != "taus_sec" and k != "adev_per_axis"},
                     ensure_ascii=False, indent=2))
    print("Allan deviation (tau_sec, AD x/y/z):")
    for tau, row in zip(taus, adev):
        print("  %8.3f  %s" % (tau, " ".join("%.6g" % v for v in row)))
    if args.out:
        with open(args.out, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)
        print("WROTE", args.out)


if __name__ == "__main__":
    main()
