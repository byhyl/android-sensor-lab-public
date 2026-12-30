# -*- coding: utf-8 -*-
"""多摄相对外参标定（两模式：simultaneous_board / sequential_static）。

几何：
- 两相机同时/依次拍摄同一块已知棋盘（内角点行列数、方格边长已知）；
- 每台相机已有内参 K 与 Brown-Conrady 畸变；对每对图像分别 PnP 求
  "棋盘->相机" 位姿 (R0,t0) / (R1,t1)；
- 相对外参定义：X_cam1 = R_rel * X_cam0 + t_rel（from=0, to=1 的坐标变换），
  由同一棋盘位姿消去棋盘坐标得到：
      R_rel = R1 * R0^T,  t_rel = t1 - R_rel * t0；
- 两模式只差采集方式（时间同步 vs 静止顺序拍），几何一致：
  simultaneous_board 要求两图同帧拍摄；sequential_static 要求两图拍摄之间
  棋盘与设备都不动，否则外参无意义（结果为无效并写明原因）。

棋盘坐标系规范化消歧：
checkerboard.py 按"图像左上角"规范化每帧棋盘坐标系，两台相机看到的棋盘可能
相差一个矩形二面体对称（行/列翻转）；本模块枚举 4 种（方形棋盘 8 种）对称变换，
选择多对图像间相对位姿最一致的一组。
"""
from __future__ import annotations

import math

import numpy as np

import zhang


# ---------------------------------------------------------------------------
# 旋转工具
# ---------------------------------------------------------------------------
def rot_angle_deg(R):
    tr = np.clip((np.trace(np.asarray(R, dtype=np.float64)) - 1.0) * 0.5, -1.0, 1.0)
    return float(math.degrees(math.acos(tr)))


def quat_from_R(R):
    R = np.asarray(R, dtype=np.float64)
    tr = np.trace(R)
    if tr > 0:
        s = math.sqrt(tr + 1.0) * 2.0
        w = 0.25 * s
        x = (R[2, 1] - R[1, 2]) / s
        y = (R[0, 2] - R[2, 0]) / s
        z = (R[1, 0] - R[0, 1]) / s
    elif R[0, 0] > R[1, 1] and R[0, 0] > R[2, 2]:
        s = math.sqrt(1.0 + R[0, 0] - R[1, 1] - R[2, 2]) * 2.0
        w = (R[2, 1] - R[1, 2]) / s
        x = 0.25 * s
        y = (R[0, 1] + R[1, 0]) / s
        z = (R[0, 2] + R[2, 0]) / s
    elif R[1, 1] > R[2, 2]:
        s = math.sqrt(1.0 + R[1, 1] - R[0, 0] - R[2, 2]) * 2.0
        w = (R[0, 2] - R[2, 0]) / s
        x = (R[0, 1] + R[1, 0]) / s
        y = 0.25 * s
        z = (R[1, 2] + R[2, 1]) / s
    else:
        s = math.sqrt(1.0 + R[2, 2] - R[0, 0] - R[1, 1]) * 2.0
        w = (R[1, 0] - R[0, 1]) / s
        x = (R[0, 2] + R[2, 0]) / s
        y = (R[1, 2] + R[2, 1]) / s
        z = 0.25 * s
    q = np.array([w, x, y, z], dtype=np.float64)
    return q / np.linalg.norm(q)


def R_from_quat(q):
    w, x, y, z = np.asarray(q, dtype=np.float64) / np.linalg.norm(q)
    return np.array([
        [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
        [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
        [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
    ], dtype=np.float64)


def mean_rotation(rotations):
    """四元数平均（最大特征向量法）；rotations: [(3,3), ...]。"""
    if not rotations:
        return np.eye(3)
    A = np.zeros((4, 4), dtype=np.float64)
    for R in rotations:
        q = quat_from_R(R)
        A += np.outer(q, q)
    w, v = np.linalg.eigh(A)
    q = v[:, int(np.argmax(w))]
    if q[0] < 0:
        q = -q
    return R_from_quat(q)


# ---------------------------------------------------------------------------
# 棋盘坐标系对称变换
# ---------------------------------------------------------------------------
def dihedral_symmetries(rows, cols):
    """返回 (name, mapping) 列表；mapping: physical (row,col) -> cam 坐标系 (row,col)。

    物理棋盘坐标系取相机 0 的规范化坐标系；相机 1 的规范化只可能相差
    矩形二面体对称（行列翻转；方形棋盘还含转置）。
    """
    maps = [
        ("identity", lambda r, c: (r, c)),
        ("flip_rows", lambda r, c: (rows - 1 - r, c)),
        ("flip_cols", lambda r, c: (r, cols - 1 - c)),
        ("flip_both", lambda r, c: (rows - 1 - r, cols - 1 - c)),
    ]
    if rows == cols:
        maps += [
            ("transpose", lambda r, c: (c, r)),
            ("transpose_flip_rows", lambda r, c: (cols - 1 - c, r)),
            ("transpose_flip_cols", lambda r, c: (c, rows - 1 - r)),
            ("transpose_flip_both", lambda r, c: (cols - 1 - c, rows - 1 - r)),
        ]
    return maps


def reorder_corners(corners, rows, cols, mapping):
    """把相机 1 的角点数组按对称映射重排到物理棋盘 (row,col) 行优先顺序。"""
    corners = np.asarray(corners, dtype=np.float64)
    out = np.zeros((rows * cols, 2), dtype=np.float64)
    for r in range(rows):
        for c in range(cols):
            r1, c1 = mapping(r, c)
            out[r * cols + c] = corners[r1 * cols + c1]
    return out


# ---------------------------------------------------------------------------
# PnP
# ---------------------------------------------------------------------------
def estimate_pose(obj, uv, K, dist, max_iter=40):
    """单帧 PnP（单应初值 + LM），返回 (R,t,rms)。obj:(N,3)、uv:(N,2)。"""
    obj = np.asarray(obj, dtype=np.float64)
    uv = np.asarray(uv, dtype=np.float64)
    H = zhang.homography_dlt(obj[:, :2], uv)
    R0, t0 = zhang.pose_from_homography(H, K, obj)
    return zhang.refine_pose(obj, uv, K, dist, R0, t0, max_iter=max_iter)


# ---------------------------------------------------------------------------
# 主函数
# ---------------------------------------------------------------------------
def estimate_relative_pose(pair_obs, K0, dist0, K1, dist1, obj,
                           mode="simultaneous_board", min_pairs=1, verbose=False):
    """估计相机 0 -> 相机 1 的相对外参。

    每对图像独立 PnP；由于每帧棋盘坐标系由角点检测"图像左上角"规范化，
    不同帧/不同相机的棋盘坐标系可能相差矩形二面体对称（行/列翻转）。
    因此对每对图像枚举 4（方形 8）种对称映射，各自得到一个相对位姿候选；
    再以"多对图像相互一致"为准则做全局一致性选择（RANSAC 投票）：
    某对图像的候选与其它图像对候选在旋转/平移上一致 → 该候选为内点。
    这样即使逐帧发生 180° 翻转，也能得到一致的外参。

    pair_obs: 列表，每项 dict {"uv0": (N,2), "uv1": (N,2), "rows": int, "cols": int}。
    mode: "simultaneous_board" 或 "sequential_static"（仅影响 method 标注与说明）。
    返回 dict：R(3x3), t(3,), rms_px, method, valid, notes, num_pairs,
               pair_rms_px, symmetry。
    """
    notes = []
    num_pairs = len(pair_obs)
    if num_pairs < min_pairs:
        return {"valid": False, "R": None, "t": None, "rms_px": None,
                "method": mode, "num_pairs": num_pairs,
                "notes": notes + ["有效图像对不足（%d 对，至少需要 %d 对）"
                                  % (num_pairs, min_pairs)],
                "symmetry": None}
    rows = int(pair_obs[0]["rows"])
    cols = int(pair_obs[0]["cols"])
    obj = np.asarray(obj, dtype=np.float64)
    if rows * cols != len(obj):
        return {"valid": False, "R": None, "t": None, "rms_px": None,
                "method": mode, "num_pairs": num_pairs,
                "notes": ["棋盘行列数与角点数量不一致"], "symmetry": None}

    # 相机 0 每对图像的位姿（相机 0 的规范化坐标系即参考棋盘坐标系）
    poses0 = []
    for p in pair_obs:
        R, t, _ = estimate_pose(obj, p["uv0"], K0, dist0)
        poses0.append((R, t))

    syms = dihedral_symmetries(rows, cols)
    candidates = []  # 每对图像 -> 各对称候选
    for i, p in enumerate(pair_obs):
        cand = []
        for name, mapping in syms:
            uv1p = reorder_corners(p["uv1"], rows, cols, mapping)
            try:
                R1, t1, rms1 = estimate_pose(obj, uv1p, K1, dist1)
            except Exception:
                cand.append({"name": name, "mapping": mapping, "R": None, "t": None})
                continue
            R0, t0 = poses0[i]
            R_rel = R1 @ R0.T
            t_rel = t1 - R_rel @ t0
            # 该对的自投影残差（用 cam0 位姿 + 候选相对位姿预测 cam1）
            pred = zhang.project_points(K1, dist1, R_rel @ R0, R_rel @ t0 + t_rel, obj)
            e = pred - uv1p
            rms_pair = float(np.sqrt(np.mean(np.sum(e * e, axis=1))))
            cand.append({"name": name, "mapping": mapping, "R": R_rel, "t": t_rel,
                         "rms_pair": rms_pair})
        candidates.append(cand)

    rot_tol_deg = 2.0
    trans_tol_mm = 20.0

    def _match(base_R, base_t, cand):
        best = None
        for c in cand:
            if c["R"] is None:
                continue
            dev = rot_angle_deg(base_R.T @ c["R"])
            dt = float(np.linalg.norm(c["t"] - base_t) * 1000.0)
            score = dev + 0.1 * dt
            if best is None or score < best[0]:
                best = (score, dev, dt, c)
        return best

    # RANSAC 式投票：以任一对图像的任一候选为参考，统计多对图像中的一致候选
    best_hyp = None
    for ref in range(num_pairs):
        for c in candidates[ref]:
            if c["R"] is None:
                continue
            inliers = []
            devs = []
            for i in range(num_pairs):
                m = _match(c["R"], c["t"], candidates[i])
                if m is None:
                    continue
                score, dev, dt, cc = m
                if dev <= rot_tol_deg and dt <= trans_tol_mm:
                    inliers.append((i, cc))
                    devs.append(dev)
            if not inliers:
                continue
            mean_dev = float(np.mean(devs))
            hyp = {"support": len(inliers), "mean_dev": mean_dev,
                   "inliers": inliers,
                   "mappings": [cc["name"] for _, cc in inliers]}
            if (best_hyp is None or
                    hyp["support"] > best_hyp["support"] or
                    (hyp["support"] == best_hyp["support"] and
                     hyp["mean_dev"] < best_hyp["mean_dev"])):
                best_hyp = hyp
    if best_hyp is None or not best_hyp["inliers"]:
        return {"valid": False, "R": None, "t": None, "rms_px": None,
                "method": mode, "num_pairs": num_pairs,
                "notes": notes + ["多摄相对位姿一致性求解失败（各图像对候选均不一致）"],
                "symmetry": None}

    inliers = best_hyp["inliers"]
    R_rel = mean_rotation([cc["R"] for _, cc in inliers])
    t_arr = np.array([cc["t"] for _, cc in inliers])
    t_rel = np.mean(t_arr, axis=0)
    # 以一致外参重新投影，计算 RMS
    sq = []
    pair_rms = []
    for i, cc in inliers:
        R0, t0 = poses0[i]
        mapping = cc["mapping"]
        uv1p = reorder_corners(pair_obs[i]["uv1"], rows, cols, mapping)
        pred = zhang.project_points(K1, dist1, R_rel @ R0, R_rel @ t0 + t_rel, obj)
        e = pred - uv1p
        e2 = np.sum(e * e, axis=1)
        sq.append(e2)
        pair_rms.append(float(np.sqrt(np.mean(e2))))
    sq_all = np.concatenate(sq) if sq else np.array([0.0])
    rms_px = float(np.sqrt(np.mean(sq_all)))

    if len(inliers) < num_pairs:
        notes.append("%d/%d 对图像与其他图像对不一致（可能因逐帧棋盘坐标系翻转或误检），"
                     "已剔除。" % (num_pairs - len(inliers), num_pairs))
    if len(set(best_hyp["mappings"])) > 1:
        notes.append("各图像对的棋盘坐标系对称关系不一致（已按逐对消歧处理）。")
    if mode == "sequential_static":
        notes.append("sequential_static：假设两相机拍摄之间棋盘与设备均保持静止；"
                     "若期间有移动，本外参无效，需重新采集。")
    if len(inliers) < 3:
        notes.append("参与解算的图像对仅 %d 对（推荐 >= 3 对）：外参精度有限。"
                     % len(inliers))
    symmetry = (best_hyp["mappings"][0] if len(set(best_hyp["mappings"])) == 1
                else "per_frame")
    valid = True
    method = "simultaneous_board" if mode == "simultaneous_board" else "sequential_static"
    return {"valid": valid, "R": R_rel, "t": t_rel, "rms_px": rms_px,
            "method": method, "num_pairs": len(inliers), "notes": notes,
            "pair_rms_px": pair_rms, "symmetry": symmetry,
            "num_inlier_pairs": len(inliers), "num_total_pairs": num_pairs}

    return {"valid": valid, "R": R_rel, "t": t_rel, "rms_px": rms_px,
            "method": method, "num_pairs": num_pairs, "notes": notes,
            "pair_rms_px": pair_rms, "symmetry": best["name"],
            "rot_dev_deg": [float(x) for x in best["rot_dev"]],
            "t_dev_mm": [float(x) for x in best["t_dev_mm"]]}
