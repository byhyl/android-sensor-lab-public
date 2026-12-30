# -*- coding: utf-8 -*-
"""IMU-相机手眼旋转标定（Tsai-Lenz 类线性旋转手眼，纯 numpy）。

场景：
- 相机与 IMU 刚性固连；标定期间棋盘（世界参考）静止，相机随设备运动；
- 相机运动由每帧"棋盘->相机"位姿给出：R_cb(i)；
- IMU 只有角速度（rad/s，设备/IMU 坐标系），对任意两帧 i->j 积分得到
  IMU 相对旋转 A_ij（IMU 坐标系），相机相对旋转 B_ij = R_cb(j) R_cb(i)^T；
- 手眼方程 B = X A X^T，等价 Tsai-Lenz 形式  R_A X = X R_B
  （取 R_A = B_cam、R_B = A_imu），解得 X = R_cam_imu（imu->camera 旋转）；
- 平移不可观：陀螺仪无平移信息，加速度双重积分在标定时长内漂移不可用，
  故 translation_valid=False 并写明原因（见 CALIBRATION_FORMAT.md）。

时间基准：images[].sensor_timestamp_ns 与 imu.csv timestamp_ns 假定同源
（传感器 CLOCK_BOOTTIME 语义）；若时间不重叠则判为无效并说明。
"""
from __future__ import annotations

import math

import numpy as np

import zhang


# ---------------------------------------------------------------------------
# 四元数 / 旋转
# ---------------------------------------------------------------------------
def quat_from_R(R):
    R = np.asarray(R, dtype=np.float64)
    tr = np.trace(R)
    if tr > 0:
        s = math.sqrt(tr + 1.0) * 2.0
        q = np.array([0.25 * s,
                      (R[2, 1] - R[1, 2]) / s,
                      (R[0, 2] - R[2, 0]) / s,
                      (R[1, 0] - R[0, 1]) / s])
    elif R[0, 0] > R[1, 1] and R[0, 0] > R[2, 2]:
        s = math.sqrt(1.0 + R[0, 0] - R[1, 1] - R[2, 2]) * 2.0
        q = np.array([(R[2, 1] - R[1, 2]) / s, 0.25 * s,
                      (R[0, 1] + R[1, 0]) / s, (R[0, 2] + R[2, 0]) / s])
    elif R[1, 1] > R[2, 2]:
        s = math.sqrt(1.0 + R[1, 1] - R[0, 0] - R[2, 2]) * 2.0
        q = np.array([(R[0, 2] - R[2, 0]) / s, (R[0, 1] + R[1, 0]) / s,
                      0.25 * s, (R[1, 2] + R[2, 1]) / s])
    else:
        s = math.sqrt(1.0 + R[2, 2] - R[0, 0] - R[1, 1]) * 2.0
        q = np.array([(R[1, 0] - R[0, 1]) / s, (R[0, 2] + R[2, 0]) / s,
                      (R[1, 2] + R[2, 1]) / s, 0.25 * s])
    q = q / np.linalg.norm(q)
    if q[0] < 0:
        q = -q
    return q


def R_from_quat(q):
    q = np.asarray(q, dtype=np.float64)
    q = q / np.linalg.norm(q)
    w, x, y, z = q
    return np.array([
        [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
        [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
        [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
    ], dtype=np.float64)


def rot_angle_deg(R):
    tr = np.clip((np.trace(np.asarray(R, dtype=np.float64)) - 1.0) * 0.5, -1.0, 1.0)
    return float(math.degrees(math.acos(tr)))


def _rotvec_to_R(rv):
    return zhang.rodrigues(rv)


# ---------------------------------------------------------------------------
# 陀螺积分
# ---------------------------------------------------------------------------
def _gyro_omega_at(imu_t, gyro, t):
    """线性插值 t 时刻角速度；t 超出范围返回 None。"""
    if t < imu_t[0] or t > imu_t[-1]:
        return None
    j = int(np.searchsorted(imu_t, t))
    if j <= 0:
        return gyro[0].copy()
    if j >= len(imu_t):
        return gyro[-1].copy()
    t0, t1 = imu_t[j - 1], imu_t[j]
    if t1 <= t0:
        return gyro[j].copy()
    a = (t - t0) / (t1 - t0)
    return (1.0 - a) * gyro[j - 1] + a * gyro[j]


def integrate_gyro(imu_t, gyro, t0, t1):
    """对 [t0,t1] 积分角速度，返回 delta R（姿态增量：R_wi(t1) = R_wi(t0) @ dR）。

    采用逐样本右乘 exp([omega*dt]) 的组合，比直接累加旋转向量更准确。
    返回 (dR, ok)。
    """
    if t0 > t1:
        t0, t1 = t1, t0
    imu_t = np.asarray(imu_t, dtype=np.float64)
    gyro = np.asarray(gyro, dtype=np.float64)
    if imu_t.size < 2:
        return None, False
    if t0 < imu_t[0] - 1e-9 or t1 > imu_t[-1] + 1e-9:
        return None, False
    # 采样点：t0, 中间 IMU 样本, t1
    idx = np.nonzero((imu_t > t0) & (imu_t < t1))[0]
    times = np.concatenate([[t0], imu_t[idx], [t1]])
    dR = np.eye(3)
    for k in range(len(times) - 1):
        ta, tb = times[k], times[k + 1]
        dt_s = (tb - ta) * 1e-9  # 时间戳单位纳秒，角速度单位 rad/s
        if dt_s <= 1e-12:
            continue
        wa = _gyro_omega_at(imu_t, gyro, ta)
        wb = _gyro_omega_at(imu_t, gyro, tb)
        if wa is None or wb is None:
            return None, False
        w = 0.5 * (wa + wb)
        # R_wi(t_{k+1}) = R_wi(t_k) @ exp([w*dt])，按时间顺序右乘
        dR = dR @ _rotvec_to_R(w * dt_s)
    return dR, True


# ---------------------------------------------------------------------------
# 线性旋转手眼（四元数最小二乘；与 Tsai-Lenz 轴角线性解法同类）
# ---------------------------------------------------------------------------
def _quat_left(q):
    w, x, y, z = q
    return np.array([[w, -x, -y, -z],
                     [x, w, -z, y],
                     [y, z, w, -x],
                     [z, -y, x, w]], dtype=np.float64)


def _quat_right(q):
    w, x, y, z = q
    return np.array([[w, -x, -y, -z],
                     [x, w, z, -y],
                     [y, -z, w, x],
                     [z, y, -x, w]], dtype=np.float64)


def solve_rotation_handeye(pairs_A, pairs_B):
    """解 R_A X = X R_B（均为 3x3 旋转）。

    输入 pairs_A/pairs_B: 等长列表。返回 (X, residual_deg_list, info)。
    方法：四元数线性方程 (L(q_A) - R(q_B)) q_X = 0，取最小奇异向量。
    与 Tsai-Lenz 的轴角线性解法同属线性旋转手眼方法。
    """
    n = len(pairs_A)
    if n < 2:
        return None, [], {"reason": "旋转对不足（%d），至少需要 2 对" % n}
    M = np.zeros((4 * n, 4), dtype=np.float64)
    for i in range(n):
        qA = quat_from_R(pairs_A[i])
        qB = quat_from_R(pairs_B[i])
        M[4 * i:4 * i + 4, :] = _quat_left(qA) - _quat_right(qB)
    # 归一化行，避免不同旋转幅值权重差异
    _, S, Vt = np.linalg.svd(M)
    qX = Vt[-1]
    qX = qX / np.linalg.norm(qX)
    if qX[0] < 0:
        qX = -qX
    X = R_from_quat(qX)
    # 条件数指标
    cond = float(S[-1] / max(S[0], 1e-15))
    residuals = []
    for i in range(n):
        Rres = pairs_A[i] @ X @ pairs_B[i].T @ X.T
        residuals.append(rot_angle_deg(Rres))
    return X, residuals, {"cond": cond, "num_pairs": n}


# ---------------------------------------------------------------------------
# 主入口
# ---------------------------------------------------------------------------
def load_imu_csv(path):
    """读取 imu.csv（CALIBRATION_FORMAT.md §1.2 固定表头），容忍部分字段为空。

    App 采集约定的行/列语义（Lead 确认）：
    - 每行 timestamp_ns 是**陀螺事件**时间（若设备有陀螺仪）；加速度三列是
      "该时刻之前最近一次加速度计采样"的零阶保持值，两传感器不保证逐样本对齐；
    - 若设备无陀螺仪：按加速度事件写行、陀螺三列留空；
    - 因此任意一组列可能为空字符串。本函数只取"陀螺三列完整"的行构造陀螺
      时间序列（这些行的时间戳就是陀螺事件时间），跳过缺陀螺的行；
      加速度列不参与手眼旋转标定（无绝对平移参考），解析时忽略其缺失。

    返回 dict(t_ns, gyro, accel, ok, reason, rows_total, rows_gyro, rows_skipped)。
    """
    import csv
    import os
    expect = ["timestamp_ns", "gyro_x", "gyro_y", "gyro_z",
              "accel_x", "accel_y", "accel_z"]
    if not path or not os.path.isfile(path):
        return {"ok": False, "reason": "数据集无 imu.csv（采集时 IMU 不可用或未记录）"}
    t, g, a = [], [], []
    rows_total = 0
    rows_skipped = 0
    try:
        with open(path, "r", encoding="utf-8", newline="") as f:
            rd = csv.reader(f)
            header = next(rd, None)
            if not header:
                return {"ok": False, "reason": "imu.csv 为空"}
            header = [h.strip() for h in header]
            try:
                idx = [header.index(k) for k in expect]
            except ValueError:
                return {"ok": False, "reason": "imu.csv 表头不符合契约: %s" % header}
            gi = idx[1:4]
            ai = idx[4:7]
            for row in rd:
                if not row or all(not str(x).strip() for x in row):
                    continue
                rows_total += 1
                if len(row) <= max(idx):
                    rows_skipped += 1
                    continue
                # 陀螺三列必须完整（缺任一列视为该行无陀螺数据）
                try:
                    gvals = [float(str(row[i]).strip()) for i in gi]
                except (ValueError, IndexError):
                    rows_skipped += 1
                    continue
                try:
                    ts = float(str(row[idx[0]]).strip())
                except (ValueError, IndexError):
                    rows_skipped += 1
                    continue
                if not (np.isfinite(ts) and np.isfinite(gvals).all()):
                    rows_skipped += 1
                    continue
                t.append(ts)
                g.append(gvals)
                # 加速度列可能为空（零阶保持或设备无加速度计）：能解析则保留
                try:
                    avals = [float(str(row[i]).strip()) for i in ai]
                    if not np.isfinite(avals).all():
                        avals = [0.0, 0.0, 0.0]
                except (ValueError, IndexError):
                    avals = [0.0, 0.0, 0.0]
                a.append(avals)
    except Exception as e:
        return {"ok": False, "reason": "imu.csv 读取失败: %s" % e}
    if len(t) < 20:
        return {"ok": False,
                "reason": "陀螺有效样本过少（%d 行，总线数 %d；可能设备无陀螺仪或 "
                          "采集时陀螺未注册）" % (len(t), rows_total),
                "rows_total": rows_total, "rows_gyro": len(t),
                "rows_skipped": rows_skipped}
    t = np.asarray(t, dtype=np.float64)
    gyro = np.asarray(g, dtype=np.float64)
    accel = np.asarray(a, dtype=np.float64)
    order = np.argsort(t)
    t, gyro, accel = t[order], gyro[order], accel[order]
    keep = np.concatenate([[True], np.diff(t) > 0])
    t, gyro, accel = t[keep], gyro[keep], accel[keep]
    if t.size < 20:
        return {"ok": False,
                "reason": "陀螺有效样本过少（去重后 %d 行）" % t.size,
                "rows_total": rows_total, "rows_gyro": int(t.size),
                "rows_skipped": rows_skipped}
    return {"ok": True, "t_ns": t, "gyro": gyro, "accel": accel,
            "reason": "", "duration_s": float((t[-1] - t[0]) / 1e9),
            "rows_total": rows_total, "rows_gyro": int(t.size),
            "rows_skipped": rows_skipped}


def board_symmetries(rows, cols, square_m):
    """棋盘坐标系可能相差的矩形二面体对称（4 个，含反射），以 3D 旋转表示。

    返回 [(name, G(3x3), d(3,)), ...]，定义为 物理坐标 = G * 观测坐标 + d
    （观测=checkerboard 规范化后的棋盘坐标系）。
    反射（行/列翻转）可由绕平面内轴的 180° 旋转实现（投影不变），因此同样
    对应一个 proper 旋转 G。
    """
    sq = float(square_m)
    I = np.eye(3)
    Gz = np.diag([-1.0, -1.0, 1.0])   # 面内 180°
    Gx = np.diag([1.0, -1.0, -1.0])   # 关于 x 轴 180°，平面内效果=行翻转
    Gy = np.diag([-1.0, 1.0, -1.0])   # 关于 y 轴 180°，平面内效果=列翻转
    dz = np.array([(cols - 1) * sq, (rows - 1) * sq, 0.0])
    dx = np.array([0.0, (rows - 1) * sq, 0.0])
    dy = np.array([(cols - 1) * sq, 0.0, 0.0])
    syms = [("identity", I, np.zeros(3)), ("rot180", Gz, dz),
            ("flip_rows", Gx, dx), ("flip_cols", Gy, dy)]
    if rows == cols:
        # 方形棋盘还有转置类对称；当前矩形棋盘的 90° 旋转不保持 9x6 尺寸
        pass
    return syms


def correct_pose(R_est, t_est, G, d):
    """把观测棋盘坐标系位姿校正到物理棋盘坐标系：T_phys = T_est ∘ σ^{-1}。"""
    R_c = np.asarray(R_est, dtype=np.float64) @ G
    t_c = np.asarray(t_est, dtype=np.float64) - R_c @ d
    return R_c, t_c


def flip_pose(R_phys, t_phys, G, d):
    """由物理位姿生成"观测规范化坐标系"下的位姿（用于合成测试）。"""
    R_o = np.asarray(R_phys, dtype=np.float64) @ G
    t_o = np.asarray(t_phys, dtype=np.float64) + np.asarray(R_phys, dtype=np.float64) @ d
    return R_o, t_o


def calibrate_rotation(board_poses, timestamps_ns, imu, camera_id="0",
                       min_angle_deg=6.0, max_pairs=400, verbose=False,
                       rows=None, cols=None, square_m=None):
    """IMU-相机手眼旋转标定。

    board_poses: 每帧 (R_cb, t_cb) 或 None（检测失败帧）；R_cb 为棋盘->相机。
    timestamps_ns: 每帧的图像传感器时间戳（与 imu 同时间基准）。
    imu: load_imu_csv 的返回值。
    rows/cols/square_m: 若给出，则消解逐帧棋盘坐标系二面体对称歧义
        （checkerboard 按图像左上角规范化，不同帧坐标系可能相差行/列翻转或 180°）。

    返回 dict：R(imu->camera) 或 None、rms_deg、valid、translation_valid=False、notes。
    """
    notes = []
    if not imu or not imu.get("ok"):
        return {"valid": False, "R": None, "rms_deg": None,
                "method": "hand_eye_rotation_tsai_lenz",
                "translation_valid": False, "num_pairs": 0,
                "notes": ["无可用 IMU 数据，无法进行旋转手眼标定："
                          + (imu.get("reason", "") if imu else "imu 数据缺失")]}
    t_imu = imu["t_ns"]
    gyro = imu["gyro"]
    frames = []  # [frame_index, R, t, ts]
    for i, p in enumerate(board_poses):
        if p is None:
            continue
        ts = timestamps_ns[i] if i < len(timestamps_ns) else None
        if ts is None or not np.isfinite(ts):
            continue
        if ts < t_imu[0] or ts > t_imu[-1]:
            continue
        frames.append([i, np.asarray(p[0], dtype=np.float64),
                       np.asarray(p[1], dtype=np.float64), float(ts)])
    nf = len(frames)
    if nf < 3:
        return {"valid": False, "R": None, "rms_deg": None,
                "method": "hand_eye_rotation_tsai_lenz", "translation_valid": False,
                "num_pairs": 0,
                "notes": ["可关联 IMU 时间戳的有效图像不足（%d 帧），无法手眼标定"
                          % nf]}

    # 旋转对：用 IMU 积分得到的相对旋转角作为选对准则（与棋盘坐标系无关）
    pair_defs = []  # (a, b, A_imu)
    for a in range(nf):
        for b in range(a + 1, nf):
            dR, ok = integrate_gyro(t_imu, gyro, frames[a][3], frames[b][3])
            if not ok:
                continue
            A_imu = dR.T
            if rot_angle_deg(A_imu) < min_angle_deg:
                continue
            pair_defs.append((a, b, A_imu))
            if len(pair_defs) >= max_pairs:
                break
        if len(pair_defs) >= max_pairs:
            break
    if len(pair_defs) < 3:
        return {"valid": False, "R": None, "rms_deg": None,
                "method": "hand_eye_rotation_tsai_lenz", "translation_valid": False,
                "num_pairs": len(pair_defs),
                "notes": ["有效旋转对不足（%d 对），需要至少 3 对且各对相对旋转 > %.1f°"
                          % (len(pair_defs), min_angle_deg)]}

    can_flip = (rows is not None and cols is not None and square_m is not None)
    if can_flip:
        syms = board_symmetries(rows, cols, square_m)
    else:
        syms = [("identity", np.eye(3), np.zeros(3))]

    def _eval(assign):
        """按各帧对称候选生成物理位姿并求解手眼，返回 (X, rms, cur, pairs_A, info)。"""
        cur = []
        for j, fr in enumerate(frames):
            name, G, d = syms[assign[j]]
            cur.append(correct_pose(fr[1], fr[2], G, d))
        pairs_A = []
        pairs_B = []
        for (a, b, A_imu) in pair_defs:
            pairs_A.append(cur[b][0] @ cur[a][0].T)
            pairs_B.append(A_imu)
        X, residuals, info = solve_rotation_handeye(pairs_A, pairs_B)
        if X is None:
            return None
        rms = float(np.sqrt(np.mean(np.array(residuals) ** 2)))
        return X, rms, cur, pairs_A, info

    # 消解逐帧对称歧义：帧 0 固定 identity（全局对称不影响相对旋转/手眼解）
    best = None
    if can_flip and len(syms) > 1:
        if nf <= 7:
            import itertools
            for tail in itertools.product(range(len(syms)), repeat=nf - 1):
                assign = [0] + list(tail)
                ev = _eval(assign)
                if ev is None:
                    continue
                if best is None or ev[1] < best[0]:
                    best = (ev[1], assign, ev)
        else:
            rng = np.random.default_rng(0)
            starts = [[0] * nf]
            for _ in range(7):
                starts.append([0] + [int(x) for x in
                                     rng.integers(0, len(syms), nf - 1)])
            for assign0 in starts:
                assign = list(assign0)
                ev = _eval(assign)
                if ev is None:
                    continue
                for _round in range(5):
                    improved = False
                    for k in range(1, nf):
                        base = assign[k]
                        for cand in range(len(syms)):
                            if cand == base:
                                continue
                            tri = list(assign)
                            tri[k] = cand
                            ev2 = _eval(tri)
                            if ev2 is not None and ev2[1] < ev[1] - 1e-9:
                                assign = tri
                                ev = ev2
                                improved = True
                                break
                    if not improved:
                        break
                if best is None or ev[1] < best[0]:
                    best = (ev[1], assign, ev)
    else:
        assign = [0] * nf
        ev = _eval(assign)
        if ev is not None:
            best = (ev[1], assign, ev)
    if best is None:
        return {"valid": False, "R": None, "rms_deg": None,
                "method": "hand_eye_rotation_tsai_lenz", "translation_valid": False,
                "num_pairs": len(pair_defs),
                "notes": ["四元数线性手眼求解失败"]}
    rms_deg, assign, ev = best
    X, _, cur, pairs_A, info = ev
    n_flip = int(sum(1 for x in assign if x != 0))
    if can_flip and n_flip:
        names = [syms[x][0] for x in assign if x != 0]
        notes.append("检测到 %d/%d 帧棋盘坐标系与参考帧不同（%s，图像规范化导致），"
                     "已用 IMU 一致性自动校正。" % (n_flip, nf, "、".join(names)))
    if info.get("cond", 1.0) > 0.35:
        notes.append("手眼方程条件数偏大（%.2f）：旋转轴多样性不足，建议增加绕不同轴的转动"
                     % info["cond"])
    if rms_deg > 2.0:
        notes.append("手眼旋转残差 RMS 较大（%.2f°）：可能因棋盘/IMU 时间基准不一致、"
                     "陀螺零偏或标定期间棋盘移动；建议复核采集流程" % rms_deg)
    notes.append("平移不可观：陀螺仪只测角速度，IMU 无绝对平移参考；"
                 "相机-IMU 杆臂需物理测量。")
    notes.append("假设标定期间棋盘世界参考静止，且 imu.csv 与图像 sensor_timestamp_ns "
                 "同时间基准（行时间戳为陀螺事件时间，加速度列为零阶保持）。")
    return {"valid": True, "R": X, "rms_deg": rms_deg,
            "method": "hand_eye_rotation_tsai_lenz", "translation_valid": False,
            "t_m": None, "num_pairs": len(pair_defs),
            "num_frames": nf, "notes": notes, "cond": info.get("cond"),
            "flipped_frames": n_flip}
