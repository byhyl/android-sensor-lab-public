# -*- coding: utf-8 -*-
"""张正友平面棋盘格相机标定（纯 numpy，无 OpenCV）。

流程：
1. 每帧棋盘平面坐标 (X,Y,0) → 像素的单应 H（归一化 DLT）；
2. Zhang 闭式解求内参初值 K（利用 H 列向量对绝对二次曲线的约束）；
3. 由 H 分解出每帧位姿初值 R/t；
4. Brown-Conrady 畸变模型 (k1,k2,p1,p2,k3) 下的交替最小二乘：
   - 固定 K/畸变，逐帧 LM 优化位姿；
   - 固定位姿，LM 优化 9 个内参/畸变参数；
   - 交替直到 RMS 收敛；
5. 输出 fx,fy,cx,cy,skew(=0),畸变系数、整体 RMS、样本数、每帧 R/t 与 RMS。

坐标/单位约定（与 CALIBRATION_FORMAT.md 一致）：
- 棋盘坐标系：棋盘平面 z=0，内角点 (col*square_m, row*square_m, 0)，按行优先；
- 每帧 R/t 为"棋盘→相机"：X_cam = R * X_board + t（t 单位米）；
- R 输出为行主序 9 元素。
"""
from __future__ import annotations

import numpy as np


# ---------------------------------------------------------------------------
# 基础几何
# ---------------------------------------------------------------------------
def skew(v):
    return np.array([[0.0, -v[2], v[1]],
                     [v[2], 0.0, -v[0]],
                     [-v[1], v[0], 0.0]], dtype=np.float64)


def rodrigues(rvec):
    """旋转向量 (3,) -> 旋转矩阵 (3,3)。"""
    r = np.asarray(rvec, dtype=np.float64).ravel()
    theta = float(np.linalg.norm(r))
    if theta < 1e-12:
        return np.eye(3)
    k = r / theta
    Kx = skew(k)
    return (np.eye(3) + np.sin(theta) * Kx
            + (1.0 - np.cos(theta)) * (Kx @ Kx))


def inv_rodrigues(R):
    """旋转矩阵 (3,3) -> 旋转向量 (3,)。"""
    R = np.asarray(R, dtype=np.float64)
    tr = np.clip((np.trace(R) - 1.0) * 0.5, -1.0, 1.0)
    theta = float(np.arccos(tr))
    if theta < 1e-10:
        return np.zeros(3)
    if abs(np.pi - theta) < 1e-6:
        # 接近 180°：从对角/非对角元素提取轴
        A = (R + np.eye(3)) * 0.5
        axis = np.sqrt(np.clip(np.diag(A), 0.0, 1.0))
        # 修正符号，使幅值最大的分量为正
        j = int(np.argmax(axis))
        if axis[j] < 1e-12:
            axis = np.array([1.0, 0.0, 0.0])
        else:
            axis = axis / axis[j]
            if A[j, (j + 1) % 3] < 0:
                axis[(j + 1) % 3] = -axis[(j + 1) % 3]
        n = np.linalg.norm(axis)
        axis = axis / n if n > 0 else np.array([1.0, 0.0, 0.0])
        return axis * theta
    axis = np.array([R[2, 1] - R[1, 2], R[0, 2] - R[2, 0], R[1, 0] - R[0, 1]])
    axis = axis / (2.0 * np.sin(theta))
    return axis * theta


def orthonormalize(R):
    """把近似旋转矩阵投影到 SO(3)。"""
    U, _, Vt = np.linalg.svd(np.asarray(R, dtype=np.float64))
    Rn = U @ Vt
    if np.linalg.det(Rn) < 0:
        U[:, -1] *= -1.0
        Rn = U @ Vt
    return Rn


# ---------------------------------------------------------------------------
# 投影模型（Brown-Conrady）
# ---------------------------------------------------------------------------
def distort_normalized(x, y, k1, k2, p1, p2, k3):
    r2 = x * x + y * y
    radial = 1.0 + k1 * r2 + k2 * r2 * r2 + k3 * r2 * r2 * r2
    xd = x * radial + 2.0 * p1 * x * y + p2 * (r2 + 2.0 * x * x)
    yd = y * radial + p1 * (r2 + 2.0 * y * y) + 2.0 * p2 * x * y
    return xd, yd


def project_points(K, dist, R, t, obj):
    """把 (N,3) 棋盘点投影到像素坐标，返回 (N,2)。

    K: 3x3；dist: 长度 5 [k1,k2,p1,p2,k3] 或 dict；
    R,t: 棋盘->相机。
    """
    if isinstance(dist, dict):
        k1 = dist.get("k1", 0.0); k2 = dist.get("k2", 0.0)
        p1 = dist.get("p1", 0.0); p2 = dist.get("p2", 0.0); k3 = dist.get("k3", 0.0)
    else:
        k1, k2, p1, p2, k3 = np.asarray(dist, dtype=np.float64).ravel()[:5]
    P = (np.asarray(R, dtype=np.float64) @ np.asarray(obj, dtype=np.float64).T).T \
        + np.asarray(t, dtype=np.float64).ravel()
    z = P[:, 2]
    z_safe = np.where(np.abs(z) < 1e-12, 1e-12, z)
    x = P[:, 0] / z_safe
    y = P[:, 1] / z_safe
    xd, yd = distort_normalized(x, y, k1, k2, p1, p2, k3)
    u = K[0, 0] * xd + K[0, 1] * yd + K[0, 2]
    v = K[1, 1] * yd + K[1, 2]
    return np.stack([u, v], axis=1)


def undistort_points(K, dist, uv, iters=20):
    """像素点 (N,2) -> 归一化去畸变坐标 (N,2)（迭代反解 Brown-Conrady）。"""
    if isinstance(dist, dict):
        k1 = dist.get("k1", 0.0); k2 = dist.get("k2", 0.0)
        p1 = dist.get("p1", 0.0); p2 = dist.get("p2", 0.0); k3 = dist.get("k3", 0.0)
    else:
        k1, k2, p1, p2, k3 = np.asarray(dist, dtype=np.float64).ravel()[:5]
    uv = np.asarray(uv, dtype=np.float64)
    xd = (uv[:, 0] - K[0, 2]) / K[0, 0]
    yd = (uv[:, 1] - K[1, 2]) / K[1, 1]
    x, y = xd.copy(), yd.copy()
    for _ in range(iters):
        r2 = x * x + y * y
        radial = 1.0 + k1 * r2 + k2 * r2 * r2 + k3 * r2 * r2 * r2
        dx = 2.0 * p1 * x * y + p2 * (r2 + 2.0 * x * x)
        dy = p1 * (r2 + 2.0 * y * y) + 2.0 * p2 * x * y
        x = (xd - dx) / radial
        y = (yd - dy) / radial
    return np.stack([x, y], axis=1)


# ---------------------------------------------------------------------------
# 单应 / 位姿初值
# ---------------------------------------------------------------------------
def homography_dlt(src, dst):
    """N>=4 组平面点对应 (src -> dst) 的归一化 DLT，返回 3x3 H。"""
    src = np.asarray(src, dtype=np.float64)
    dst = np.asarray(dst, dtype=np.float64)
    n = src.shape[0]

    def normalize(p):
        c = p.mean(axis=0)
        d = np.sqrt(np.mean(np.sum((p - c) ** 2, axis=1)))
        s = np.sqrt(2.0) / max(d, 1e-12)
        T = np.array([[s, 0.0, -s * c[0]], [0.0, s, -s * c[1]], [0.0, 0.0, 1.0]])
        ph = (T @ np.hstack([p, np.ones((n, 1))]).T).T
        return ph[:, :2], T

    ps, Ts = normalize(src)
    pd, Td = normalize(dst)
    A = np.zeros((2 * n, 9), dtype=np.float64)
    for i in range(n):
        x, y = ps[i]
        u, v = pd[i]
        A[2 * i] = [-x, -y, -1.0, 0.0, 0.0, 0.0, u * x, u * y, u]
        A[2 * i + 1] = [0.0, 0.0, 0.0, -x, -y, -1.0, v * x, v * y, v]
    _, _, vt = np.linalg.svd(A)
    Hn = vt[-1].reshape(3, 3)
    H = np.linalg.inv(Td) @ Hn @ Ts
    if abs(H[2, 2]) > 1e-12:
        H = H / H[2, 2]
    return H


def apply_homography(H, pts):
    p = np.hstack([np.asarray(pts, dtype=np.float64), np.ones((len(pts), 1))])
    q = (H @ p.T).T
    return q[:, :2] / q[:, 2:3]


def pose_from_homography(H, K, obj):
    """由 obj(平面 z=0)->像素 的单应 H 分解出棋盘->相机位姿初值。"""
    obj = np.asarray(obj, dtype=np.float64)
    Kinv = np.linalg.inv(K)
    h = Kinv @ H
    lam = 2.0 / (np.linalg.norm(h[:, 0]) + np.linalg.norm(h[:, 1]) + 1e-15)
    r1 = lam * h[:, 0]
    r2 = lam * h[:, 1]
    t = lam * h[:, 2]
    if t[2] < 0:  # 棋盘应位于相机前方
        r1, r2, t = -r1, -r2, -t
    r3 = np.cross(r1, r2)
    R = orthonormalize(np.stack([r1, r2, r3], axis=1))
    return R, t


# ---------------------------------------------------------------------------
# LM 优化器（数值雅可比，中心差分）
# ---------------------------------------------------------------------------
def _numeric_jacobian(fun, x, f0, h_rel=1e-6):
    m = x.size
    J = np.zeros((f0.size, m), dtype=np.float64)
    for j in range(m):
        h = h_rel * max(1.0, abs(x[j]))
        xp = x.copy(); xp[j] += h
        xm = x.copy(); xm[j] -= h
        J[:, j] = (fun(xp) - fun(xm)) / (2.0 * h)
    return J


def lm_optimize(fun, x0, max_iter=60, lam0=1e-3, verbose=False,
                bounds=None, cost_tol=1e-14):
    """Levenberg-Marquardt 最小二乘；fun(x)->残差向量。

    bounds(x)->bool 为 True 表示参数合法；不合法步长按 1/2 衰减。
    返回 (x, cost, n_iter, ok)。
    """
    x = np.array(x0, dtype=np.float64).ravel()
    r = fun(x)
    cost = 0.5 * float(r @ r)
    lam = lam0
    n_iter = 0
    for it in range(max_iter):
        n_iter = it + 1
        J = _numeric_jacobian(fun, x, r)
        g = J.T @ r
        A = J.T @ J
        diag = np.maximum(np.diag(A).copy(), 1e-12)
        accepted = False
        for _ in range(40):
            M = A + lam * np.diag(diag)
            try:
                delta = np.linalg.solve(M, -g)
            except np.linalg.LinAlgError:
                lam *= 10.0
                continue
            step = 1.0
            ok_bounds = bounds is None or bounds(x + delta)
            for _ in range(20):
                xn = x + step * delta
                if bounds is not None and not bounds(xn):
                    step *= 0.5
                    continue
                rn = fun(xn)
                cn = 0.5 * float(rn @ rn)
                if np.isfinite(cn) and cn < cost:
                    accepted = True
                    break
                step *= 0.5
            if accepted:
                break
            lam *= 10.0
            if lam > 1e14:
                break
        if not accepted:
            break
        x = xn
        r = rn
        rel = (cost - cn) / max(cost, 1e-30)
        cost = cn
        lam = max(lam * 0.3, 1e-12)
        if verbose:
            print("    lm it=%d cost=%.6g lam=%.3g" % (it, cost, lam))
        if rel < cost_tol:
            break
    return x, cost, n_iter, True


# ---------------------------------------------------------------------------
# 联合优化（内参 + 全部位姿，块状雅可比，numpy 实现）
# ---------------------------------------------------------------------------
def _resid_view(K, dist, R, t, obj, uv):
    return (project_points(K, dist, R, t, obj) - uv).ravel()


def _resid_all(K, dist, poses, views):
    out = []
    for i, v in enumerate(views):
        obj = np.asarray(v["obj"], dtype=np.float64)
        uv = np.asarray(v["uv"], dtype=np.float64)
        R, t = poses[i]
        out.append(_resid_view(K, dist, R, t, obj, uv))
    return np.concatenate(out)


def joint_lm(views, image_size, x0, n_intr, max_iter=80, lam0=1e-3,
             verbose=False):
    """联合 LM：参数 x = [内参 n_intr 个, 每帧位姿 6 个]。

    内参前 4 个固定为 fx,fy,cx,cy；若 n_intr>4 则其为 Brown-Conrady
    畸变 k1,k2,p1,p2,k3 的前 n_intr-4 个。
    雅可比利用块结构：内参影响全部残差，位姿只影响本帧残差。
    """
    w, h = image_size
    num_views = len(views)
    assert x0.size == n_intr + 6 * num_views

    def unpack(x):
        fx, fy, cx, cy = x[0:4]
        K = np.array([[fx, 0.0, cx], [0.0, fy, cy], [0.0, 0.0, 1.0]])
        dist = np.zeros(5)
        dist[:max(0, n_intr - 4)] = x[4:n_intr]
        poses = []
        for i in range(num_views):
            b = x[n_intr + 6 * i: n_intr + 6 * i + 6]
            poses.append((rodrigues(b[:3]), b[3:6]))
        return K, dist, poses

    def fun(x):
        K, dist, poses = unpack(x)
        return _resid_all(K, dist, poses, views)

    def valid(x):
        fx, fy, cx, cy = x[0:4]
        m = max(w, h)
        if not (np.isfinite(fx) and np.isfinite(fy)
                and np.isfinite(cx) and np.isfinite(cy)):
            return False
        if not (0.05 * m <= fx <= 50.0 * m and 0.05 * m <= fy <= 50.0 * m):
            return False
        if not (-2.0 * w <= cx <= 3.0 * w and -2.0 * h <= cy <= 3.0 * h):
            return False
        if np.any(np.abs(x[4:n_intr]) > 20.0):
            return False
        return True

    x = np.array(x0, dtype=np.float64).ravel()
    r = fun(x)
    cost = 0.5 * float(r @ r)
    lam = lam0
    total_iters = 0
    for it in range(max_iter):
        total_iters = it + 1
        n_res = r.size
        J = np.zeros((n_res, x.size), dtype=np.float64)
        # 内参列：中心差分，影响全部残差
        for j in range(n_intr):
            hstep = 1e-6 * max(1.0, abs(x[j]))
            xp = x.copy(); xp[j] += hstep
            xm = x.copy(); xm[j] -= hstep
            J[:, j] = (fun(xp) - fun(xm)) / (2.0 * hstep)
        # 位姿列：只影响本帧
        K, dist, poses = unpack(x)
        row_offsets = []
        acc = 0
        for v in views:
            row_offsets.append(acc)
            acc += 2 * np.asarray(v["obj"]).shape[0]
        col = n_intr
        for i, v in enumerate(views):
            obj = np.asarray(v["obj"], dtype=np.float64)
            uv = np.asarray(v["uv"], dtype=np.float64)
            row0 = row_offsets[i]
            for j in range(6):
                hstep = 1e-6 * max(1.0, abs(x[col + j]))
                xp = x.copy(); xp[col + j] += hstep
                xm = x.copy(); xm[col + j] -= hstep
                Kp, distp, posep = unpack(xp)
                Km, distm, posem = unpack(xm)
                rp = _resid_view(Kp, distp, posep[i][0], posep[i][1], obj, uv)
                rm = _resid_view(Km, distm, posem[i][0], posem[i][1], obj, uv)
                nrow = 2 * np.asarray(v["obj"]).shape[0]
                J[row0:row0 + nrow, col + j] = (rp - rm) / (2.0 * hstep)
            col += 6
        g = J.T @ r
        A = J.T @ J
        diag = np.maximum(np.diag(A).copy(), 1e-12)
        accepted = False
        for _ in range(40):
            M = A + lam * np.diag(diag)
            try:
                delta = np.linalg.solve(M, -g)
            except np.linalg.LinAlgError:
                lam *= 10.0
                continue
            step = 1.0
            for _ in range(25):
                xn = x + step * delta
                if not valid(xn):
                    step *= 0.5
                    continue
                rn = fun(xn)
                cn = 0.5 * float(rn @ rn)
                if np.isfinite(cn) and cn < cost:
                    accepted = True
                    break
                step *= 0.5
            if accepted:
                break
            lam *= 10.0
            if lam > 1e14:
                break
        if not accepted:
            break
        x = xn
        r = rn
        rel = (cost - cn) / max(cost, 1e-30)
        cost = cn
        lam = max(lam * 0.3, 1e-12)
        if verbose:
            print("    joint it=%d cost=%.6g lam=%.3g" % (it, cost, lam))
        if rel < 1e-15:
            break
    return x, cost, total_iters


# ---------------------------------------------------------------------------
# Zhang 闭式内参
# ---------------------------------------------------------------------------
def zhang_closed_form_K(homographies):
    """由多帧单应矩阵求内参初值；失败返回 None。"""
    rows = []
    for H in homographies:
        h1 = H[:, 0]
        h2 = H[:, 1]
        # v_ij 系数向量（b = [B11,B12,B22,B13,B23,B33]）
        def v_ij(hi, hj):
            return np.array([
                hi[0] * hj[0],
                hi[0] * hj[1] + hi[1] * hj[0],
                hi[1] * hj[1],
                hi[2] * hj[0] + hi[0] * hj[2],
                hi[2] * hj[1] + hi[1] * hj[2],
                hi[2] * hj[2],
            ], dtype=np.float64)
        rows.append(v_ij(h1, h1) - v_ij(h2, h2))
        rows.append(v_ij(h1, h2))
    V = np.vstack(rows)
    if V.shape[0] < 5:
        return None
    _, _, vt = np.linalg.svd(V)
    b = vt[-1]
    b = b / (b[5] if abs(b[5]) > 1e-15 else 1.0)
    B11, B12, B22, B13, B23, B33 = b
    denom = B11 * B22 - B12 * B12
    if abs(denom) < 1e-18 or abs(B11) < 1e-18:
        return None
    cy = (B12 * B13 - B11 * B23) / denom
    lam = B33 - (B13 * B13 + cy * (B12 * B13 - B11 * B23)) / B11
    if lam / B11 < 0:
        return None
    fx = float(np.sqrt(lam / B11))
    fy2 = lam * B11 / denom
    if fy2 < 0:
        return None
    fy = float(np.sqrt(fy2))
    gamma = -B12 * fx * fx * fy / lam
    cx = gamma * cy / fy - B13 * fx * fx / lam
    K = np.array([[fx, 0.0, cx], [0.0, fy, cy], [0.0, 0.0, 1.0]])
    if not np.isfinite(K).all():
        return None
    return K


# ---------------------------------------------------------------------------
# 单帧位姿优化 / 内参优化
# ---------------------------------------------------------------------------
def _dist_vec(dist):
    if isinstance(dist, dict):
        return np.array([dist.get("k1", 0.0), dist.get("k2", 0.0),
                         dist.get("p1", 0.0), dist.get("p2", 0.0),
                         dist.get("k3", 0.0)], dtype=np.float64)
    return np.asarray(dist, dtype=np.float64).ravel()[:5]


def refine_pose(obj, uv, K, dist, R0, t0, max_iter=40):
    """LM 优化单帧位姿（旋转向量 + 平移），返回 (R,t,rms)。"""
    distv = _dist_vec(dist)
    obj = np.asarray(obj, dtype=np.float64)
    uv = np.asarray(uv, dtype=np.float64)
    rv0 = inv_rodrigues(R0)

    def fun(x):
        R = rodrigues(x[:3])
        return (project_points(K, distv, R, x[3:6], obj) - uv).ravel()

    def bounds(x):
        return np.all(np.isfinite(x)) and np.linalg.norm(x[3:6]) < 1e6

    x, cost, _, _ = lm_optimize(fun, np.concatenate([rv0, t0]), max_iter=max_iter,
                                bounds=bounds)
    R = rodrigues(x[:3])
    t = x[3:6]
    rms = float(np.sqrt(np.mean(np.sum((project_points(K, distv, R, t, obj) - uv) ** 2, axis=1))))
    return R, t, rms


def _intrinsics_vector(K, dist):
    return np.array([K[0, 0], K[1, 1], K[0, 2], K[1, 2],
                     dist[0], dist[1], dist[2], dist[3], dist[4]], dtype=np.float64)


def _unpack_intrinsics(x, skew=0.0):
    fx, fy, cx, cy, k1, k2, p1, p2, k3 = x
    K = np.array([[fx, skew, cx], [0.0, fy, cy], [0.0, 0.0, 1.0]])
    return K, np.array([k1, k2, p1, p2, k3], dtype=np.float64)


def _intrinsics_bounds(x, image_size):
    w, h = image_size
    fx, fy, cx, cy = x[:4]
    if not (np.isfinite(fx) and np.isfinite(fy)):
        return False
    if fx < 0.05 * max(w, h) or fy < 0.05 * max(w, h):
        return False
    if fx > 50.0 * max(w, h) or fy > 50.0 * max(w, h):
        return False
    if not (-2.0 * w <= cx <= 3.0 * w and -2.0 * h <= cy <= 3.0 * h):
        return False
    if np.any(np.abs(x[4:]) > 20.0):
        return False
    return True


def calibrate(views, image_size, fix_skew=True, verbose=False):
    """主标定入口。

    views: 列表，每项 dict 至少含 'obj' (N,3) 与 'uv' (N,2)，可选 'file'/'index'。
    image_size: (width, height)。
    返回 dict：K, dist(dict), rms, num_images, num_points, poses[{R,t,rms}], notes, valid。
    """
    w, h = image_size
    notes = []
    good = []
    for i, v in enumerate(views):
        obj = np.asarray(v.get("obj"), dtype=np.float64)
        uv = np.asarray(v.get("uv"), dtype=np.float64)
        if obj.ndim != 2 or obj.shape[1] < 2 or uv.ndim != 2 or uv.shape[1] != 2:
            notes.append("第 %d 帧数据形状非法，已跳过" % (i + 1))
            continue
        if obj.shape[0] < 6 or obj.shape[0] != uv.shape[0]:
            notes.append("第 %d 帧有效点不足（%d），已跳过" % (i + 1, obj.shape[0]))
            continue
        good.append(v)
    num_images = len(good)
    if num_images < 3:
        return {"valid": False, "num_images": num_images, "num_points": 0,
                "notes": notes + ["有效图像不足（需要至少 3 帧，推荐 >= 6 帧）"],
                "rms": None, "K": None, "dist": None, "poses": []}
    if num_images < 6:
        notes.append("有效图像仅 %d 帧（推荐 >= 6 帧）：畸变系数与焦距的可靠性下降" % num_images)

    # 1) 每帧单应 + 位姿初值
    homographies = []
    poses = []
    for v in good:
        obj = np.asarray(v["obj"], dtype=np.float64)
        uv = np.asarray(v["uv"], dtype=np.float64)
        H = homography_dlt(obj[:, :2], uv)
        homographies.append(H)
        poses.append(None)

    # 2) 闭式 K
    K = zhang_closed_form_K(homographies)
    fallback = np.array([[1.2 * max(w, h), 0.0, w / 2.0],
                         [0.0, 1.2 * max(w, h), h / 2.0],
                         [0.0, 0.0, 1.0]])
    if K is None or not _intrinsics_bounds(_intrinsics_vector(K, np.zeros(5)),
                                          (w, h)):
        notes.append("Zhang 闭式解退化，改用经验初值（fx=fy=1.2*max(w,h)）")
        K = fallback
    dist = np.zeros(5)

    # 3) 位姿初值
    for i, v in enumerate(good):
        obj = np.asarray(v["obj"], dtype=np.float64)
        R0, t0 = pose_from_homography(homographies[i], K, obj)
        R, t, rms = refine_pose(obj, np.asarray(v["uv"], dtype=np.float64), K,
                                dist, R0, t0)
        poses[i] = (R, t)

    # 4) 分阶段联合优化（内参 + 全部位姿，块状雅可比 LM）
    #    阶段 1：仅优化 fx,fy,cx,cy 与位姿，畸变固定为 0（先得到较无偏的 K 初值）
    #    阶段 2：加入畸变 k1,k2,p1,p2（8 参数）
    #    阶段 3：加入 k3（9 参数）
    x_poses = np.concatenate([np.concatenate([inv_rodrigues(poses[i][0]), poses[i][1]])
                              for i in range(num_images)])
    x_intr = _intrinsics_vector(K, np.zeros(5))
    n_outer = 0
    # 阶段 1：K 四参数 + 位姿
    x1 = np.concatenate([x_intr[:4], x_poses])
    x1, cost1, it1 = joint_lm(good, (w, h), x1, 4, max_iter=60)
    K = np.array([[x1[0], 0.0, x1[2]], [0.0, x1[1], x1[3]], [0.0, 0.0, 1.0]])
    dist = np.zeros(5)
    x_poses = x1[4:]
    n_outer += it1
    if verbose:
        print("  stage1 fx=%.2f fy=%.2f cx=%.2f cy=%.2f cost=%.6g it=%d"
              % (K[0, 0], K[1, 1], K[0, 2], K[1, 2], cost1, it1))
    # 阶段 2/3：逐步放开畸变
    for n_intr, tag in ((8, "k1,k2,p1,p2"), (9, "k1,k2,p1,p2,k3")):
        x_intr = np.concatenate([np.array([K[0, 0], K[1, 1], K[0, 2], K[1, 2]]), dist])
        if n_intr == 8:
            x_intr = x_intr[:8]
        else:
            x_intr = x_intr[:8].tolist() + [float(dist[4])]
            x_intr = np.asarray(x_intr, dtype=np.float64)
        x0 = np.concatenate([x_intr, x_poses])
        x2, cost2, it2 = joint_lm(good, (w, h), x0, n_intr, max_iter=80)
        K = np.array([[x2[0], 0.0, x2[2]], [0.0, x2[1], x2[3]], [0.0, 0.0, 1.0]])
        if n_intr == 8:
            dist = np.array([x2[4], x2[5], x2[6], x2[7], 0.0])
        else:
            dist = x2[4:9].copy()
        x_poses = x2[n_intr:]
        n_outer += it2
        if verbose:
            print("  stage[%s] cost=%.6g it=%d fx=%.2f fy=%.2f cx=%.2f cy=%.2f dist=%s"
                  % (tag, cost2, it2, K[0, 0], K[1, 1], K[0, 2], K[1, 2],
                     np.round(dist, 5).tolist()))
    poses = [(rodrigues(x_poses[6 * i: 6 * i + 3]), x_poses[6 * i + 3: 6 * i + 6])
             for i in range(num_images)]

    # 5) 最终统计
    per_view = []
    sq_total = []
    for i, v in enumerate(good):
        obj = np.asarray(v["obj"], dtype=np.float64)
        uv = np.asarray(v["uv"], dtype=np.float64)
        R, t = poses[i]
        # 位姿再精化一次（此时内参已收敛）
        R, t, rms_v = refine_pose(obj, uv, K, dist, R, t)
        poses[i] = (R, t)
        per_view.append({"R": R, "t": t, "rms_px": rms_v})
        e = project_points(K, dist, R, t, obj) - uv
        sq_total.append(np.sum(e ** 2, axis=1))
    sq_total = np.concatenate(sq_total) if sq_total else np.array([0.0])
    rms_all = float(np.sqrt(np.mean(sq_total)))
    num_points = int(sum(np.asarray(v["obj"]).shape[0] for v in good))

    dist_dict = {"k1": float(dist[0]), "k2": float(dist[1]),
                 "p1": float(dist[2]), "p2": float(dist[3]),
                 "k3": float(dist[4])}
    return {"valid": True, "K": K, "dist": dist_dict, "rms": rms_all,
            "num_images": num_images, "num_points": num_points,
            "poses": per_view, "notes": notes, "n_outer": n_outer}


def board_object_points(cols, rows, square_m):
    """标准棋盘内角点坐标（行优先，z=0，单位米）。"""
    pts = []
    for r in range(rows):
        for c in range(cols):
            pts.append([c * square_m, r * square_m, 0.0])
    return np.array(pts, dtype=np.float64)
