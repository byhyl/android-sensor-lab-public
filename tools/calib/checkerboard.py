# -*- coding: utf-8 -*-
"""棋盘格内角点检测（无需 OpenCV）。

算法链路（纯 numpy）：
1. 灰度 + 高斯平滑 + 中心差分梯度；
2. Harris 响应（结构张量）→ 5x5 非极大值抑制 → 候选角点（含棋盘外边界角点）；
3. 候选点亚像素细化：对窗口内梯度"边缘直线"做加权最小二乘交点
   （Förstner/line-intersection 迭代，精度约 0.02~0.1 px）；
4. 用四象限采样判别"内角点"：真内角点的四个对角象限同色、四邻域交替，
   棋盘外边界角点因外部背景象限同色而不满足；据此剔除边界角点；
5. 已知内角点行列数 (rows x cols)：用凸包最大面积四边形估计 4 个棋盘角点 →
   DLT 单应 → 整数格点分配 + 迭代重拟合，确定每个内角点的 (row, col)；
6. 按图像左上角规范化坐标系（行列重排），按行优先输出 corners[row*cols+col]。

失败帧不抛异常，返回 ok=False + reason（中文），供流水线写入 notes。
"""
from __future__ import annotations

import numpy as np

import pngio


class CornerDetectResult(object):
    """角点检测结果。corners 为 (N,2) 浮点像素坐标（行优先），失败时 None。"""

    def __init__(self, ok, corners=None, reason="", stats=None, shape=None):
        self.ok = bool(ok)
        self.corners = corners
        self.reason = reason
        self.stats = stats or {}
        self.shape = shape

    def __repr__(self):
        return "CornerDetectResult(ok=%r, n=%s, reason=%r)" % (
            self.ok, None if self.corners is None else len(self.corners), self.reason)


# ---------------------------------------------------------------------------
# 基础图像处理
# ---------------------------------------------------------------------------
def _gaussian_kernel(sigma):
    radius = max(1, int(round(3.0 * sigma)))
    x = np.arange(-radius, radius + 1, dtype=np.float64)
    k = np.exp(-0.5 * (x / sigma) ** 2)
    return (k / k.sum()).astype(np.float64)


def _blur(img, sigma):
    """可分离高斯模糊，边界用镜像填充。"""
    if sigma <= 0:
        return img.astype(np.float64)
    k = _gaussian_kernel(sigma)
    r = (k.size - 1) // 2
    src = img.astype(np.float64)
    h, w = src.shape
    py = np.pad(src, ((r, r), (0, 0)), mode="reflect")
    tmp = np.zeros((h, w), dtype=np.float64)
    for i, kv in enumerate(k):
        tmp += kv * py[i:i + h, :]
    px = np.pad(tmp, ((0, 0), (r, r)), mode="reflect")
    out = np.zeros((h, w), dtype=np.float64)
    for i, kv in enumerate(k):
        out += kv * px[:, i:i + w]
    return out


def _harris_response(gray, blur_sigma=1.2, tensor_sigma=2.0, k=0.04):
    sm = _blur(gray, blur_sigma)
    gy, gx = np.gradient(sm)
    Ixx = _blur(gx * gx, tensor_sigma)
    Iyy = _blur(gy * gy, tensor_sigma)
    Ixy = _blur(gx * gy, tensor_sigma)
    det = Ixx * Iyy - Ixy * Ixy
    trace = Ixx + Iyy
    return det - k * trace * trace


def _local_maxima(R, size=5):
    r = size // 2
    h, w = R.shape
    p = np.pad(R, r, mode="constant", constant_values=-np.inf)
    mx = None
    for dy in range(2 * r + 1):
        for dx in range(2 * r + 1):
            sl = p[dy:dy + h, dx:dx + w]
            mx = sl.copy() if mx is None else np.maximum(mx, sl)
    return (R >= mx) & (R > 0)


# ---------------------------------------------------------------------------
# 亚像素细化：窗口内梯度边缘直线加权最小二乘交点
# ---------------------------------------------------------------------------
def refine_subpixel(gray, pts, radius, iters=3, w_grad=True):
    """对 (N,2) 角点做亚像素细化。

    每个像素 q 处梯度 g 垂直于经过该像素的"边缘线"；角点是多条边缘线的交点，
    最小化 sum w (g^T (p - q))^2 → p = (sum w g g^T)^-1 sum w g g^T q。
    """
    if pts is None or len(pts) == 0:
        return pts
    gy, gx = np.gradient(gray.astype(np.float64))
    h, w = gray.shape
    r = max(1, int(round(radius)))
    offs = np.arange(-r, r + 1)
    oy, ox = np.meshgrid(offs, offs, indexing="ij")
    oy = oy.ravel().astype(np.intp)
    ox = ox.ravel().astype(np.intp)
    # 高斯权重
    sig = max(0.8, radius * 0.5)
    gw = np.exp(-(oy ** 2 + ox ** 2) / (2.0 * sig * sig)).astype(np.float64)
    p = np.array(pts, dtype=np.float64).copy()
    for _ in range(iters):
        xi = p[:, 0:1] + ox[None, :]
        yi = p[:, 1:2] + oy[None, :]
        valid = (xi >= 0) & (xi <= w - 1) & (yi >= 0) & (yi <= h - 1)
        xi_c = np.clip(np.rint(xi).astype(np.intp), 0, w - 1)
        yi_c = np.clip(np.rint(yi).astype(np.intp), 0, h - 1)
        gxi = gx[yi_c, xi_c]
        gyi = gy[yi_c, xi_c]
        wi = gw[None, :] * valid
        if w_grad:
            mag2 = gxi * gxi + gyi * gyi
            wi = wi * (mag2 + 1e-12)
        # 以当前点为中心的相对坐标（比用绝对像素坐标更稳）
        qx = xi - p[:, 0:1]
        qy = yi - p[:, 1:2]
        a11 = np.sum(wi * gxi * gxi, axis=1)
        a12 = np.sum(wi * gxi * gyi, axis=1)
        a22 = np.sum(wi * gyi * gyi, axis=1)
        b1 = np.sum(wi * (gxi * gxi * qx + gxi * gyi * qy), axis=1)
        b2 = np.sum(wi * (gxi * gyi * qx + gyi * gyi * qy), axis=1)
        det = a11 * a22 - a12 * a12
        good = np.abs(det) > 1e-12
        dx = np.zeros_like(det)
        dy = np.zeros_like(det)
        dx[good] = (a22[good] * b1[good] - a12[good] * b2[good]) / det[good]
        dy[good] = (-a12[good] * b1[good] + a11[good] * b2[good]) / det[good]
        step = np.stack([dx, dy], axis=1)
        # 限制单步长度，避免远离时发散
        ln = np.linalg.norm(step, axis=1)
        lim = max(1.5, radius)
        scale = np.where(ln > lim, lim / np.maximum(ln, 1e-12), 1.0)
        p += step * scale[:, None]
    return p


def _bilinear(img, xs, ys):
    """双线性插值采样。"""
    h, w = img.shape
    x0 = np.floor(xs).astype(np.intp)
    y0 = np.floor(ys).astype(np.intp)
    fx = xs - x0
    fy = ys - y0
    x0 = np.clip(x0, 0, w - 2)
    y0 = np.clip(y0, 0, h - 2)
    f00 = img[y0, x0]
    f10 = img[y0, x0 + 1]
    f01 = img[y0 + 1, x0]
    f11 = img[y0 + 1, x0 + 1]
    return (f00 * (1 - fx) * (1 - fy) + f10 * fx * (1 - fy)
            + f01 * (1 - fx) * fy + f11 * fx * fy)


def refine_subpixel_symmetry(gray, pts, spacing, iters=8, step_limit=1.0,
                             radius_factor=0.45, sigma_factor=0.35):
    """利用棋盘格内角点的"点对称"性质做高精度亚像素细化。

    棋盘格内角点周围图案在绕该点旋转 180° 下不变，因此角点处
    S(p) = sum_d w(d) [I(p+d) - I(p-d)]^2 取极小值。用 Gauss-Newton 迭代
    求解即可得到亚像素位置（对模糊/噪声不敏感，精度可达 0.01~0.05 px）。
    """
    if pts is None or len(pts) == 0:
        return pts
    gray = np.asarray(gray, dtype=np.float64)
    gy, gx = np.gradient(gray)
    h, w = gray.shape
    p = np.array(pts, dtype=np.float64).copy()
    n = len(p)
    spacing = float(max(spacing, 4.0))
    rad = int(np.clip(round(radius_factor * spacing), 3, 45))
    oy, ox = np.meshgrid(np.arange(-rad, rad + 1), np.arange(-rad, rad + 1),
                         indexing="ij")
    ox = ox.ravel().astype(np.float64)
    oy = oy.ravel().astype(np.float64)
    keep = ~((ox == 0) & (oy == 0))
    ox, oy = ox[keep], oy[keep]
    rr = np.hypot(ox, oy)
    sig = max(1.0, sigma_factor * spacing)
    wts = np.exp(-(rr * rr) / (2.0 * sig * sig))
    start = p.copy()
    for _ in range(iters):
        xp = p[:, 0:1] + ox[None, :]
        yp = p[:, 1:2] + oy[None, :]
        xm = p[:, 0:1] - ox[None, :]
        ym = p[:, 1:2] - oy[None, :]
        valid = ((xp >= 0) & (xp <= w - 1) & (yp >= 0) & (yp <= h - 1) &
                 (xm >= 0) & (xm <= w - 1) & (ym >= 0) & (ym <= h - 1))
        wv = wts[None, :] * valid
        res = _bilinear(gray, xp, yp) - _bilinear(gray, xm, ym)
        jx = _bilinear(gx, xp, yp) - _bilinear(gx, xm, ym)
        jy = _bilinear(gy, xp, yp) - _bilinear(gy, xm, ym)
        a11 = np.sum(wv * jx * jx, axis=1)
        a12 = np.sum(wv * jx * jy, axis=1)
        a22 = np.sum(wv * jy * jy, axis=1)
        b1 = -np.sum(wv * res * jx, axis=1)
        b2 = -np.sum(wv * res * jy, axis=1)
        det = a11 * a22 - a12 * a12
        good = np.abs(det) > 1e-9
        dx = np.zeros(n)
        dy = np.zeros(n)
        dx[good] = (a22[good] * b1[good] - a12[good] * b2[good]) / det[good]
        dy[good] = (-a12[good] * b1[good] + a11[good] * b2[good]) / det[good]
        step = np.stack([dx, dy], axis=1)
        ln = np.linalg.norm(step, axis=1)
        sc = np.where(ln > step_limit, step_limit / np.maximum(ln, 1e-12), 1.0)
        p += step * sc[:, None]
        # 总位移限制在 0.3*spacing 内，避免收敛到相邻格点
        drift = p - start
        dln = np.linalg.norm(drift, axis=1)
        lim = max(1.0, 0.3 * spacing)
        over = dln > lim
        if over.any():
            p[over] = start[over] + drift[over] * (lim / dln[over])[:, None]
    return p


# ---------------------------------------------------------------------------
# 四象限判别内角点
# ---------------------------------------------------------------------------
def _quadrant_means(gray, pts, spacing):
    h, w = gray.shape
    r = 0.32 * spacing
    hw = max(1, int(round(0.10 * spacing)))
    # 象限顺序: TL(-r,-r), TR(+r,-r), BL(-r,+r), BR(+r,+r)
    offs = [(-r, -r), (r, -r), (-r, r), (r, r)]
    n = len(pts)
    q = np.zeros((n, 4), dtype=np.float64)
    ok = np.ones(n, dtype=bool)
    for j, (dx, dy) in enumerate(offs):
        cx = np.clip(np.rint(pts[:, 0] + dx).astype(np.intp), 0, w - 1)
        cy = np.clip(np.rint(pts[:, 1] + dy).astype(np.intp), 0, h - 1)
        vals = np.zeros(n, dtype=np.float64)
        cnt = np.zeros(n, dtype=np.int64)
        for oy in range(-hw, hw + 1):
            for ox in range(-hw, hw + 1):
                xi = cx + ox
                yi = cy + oy
                v = (xi >= 0) & (xi < w) & (yi >= 0) & (yi < h)
                vals[v] += gray[yi[v], xi[v]]
                cnt[v] += 1
        ok &= cnt > 0
        vals = np.where(cnt > 0, vals / np.maximum(cnt, 1), 0.0)
        q[:, j] = vals
    return q, ok


def _classify_inner(gray, pts, contrast, spacing=None):
    """返回内角点掩码：四邻域交替且两对角同色。contrast 为图像灰度动态范围。

    spacing 若未给出，用第 4 近邻距离中位数估计（对噪声候选更稳健）。
    """
    n = len(pts)
    if n == 0:
        return np.zeros(0, dtype=bool)
    if spacing is None:
        d = np.linalg.norm(pts[:, None, :] - pts[None, :, :], axis=2)
        np.fill_diagonal(d, np.inf)
        k = min(4, d.shape[1] - 1)
        spacing = float(np.median(np.sort(d, axis=1)[:, k - 1]))
    q, valid = _quadrant_means(gray, pts, spacing)
    TL, TR, BL, BR = q[:, 0], q[:, 1], q[:, 2], q[:, 3]
    adj = np.stack([np.abs(TL - TR), np.abs(TR - BR),
                    np.abs(BR - BL), np.abs(BL - TL)], axis=1)
    diag = np.stack([np.abs(TL - BR), np.abs(TR - BL)], axis=1)
    t = 0.30 * contrast
    min_adj = np.min(adj, axis=1)
    max_diag = np.max(diag, axis=1)
    return valid & (min_adj > t) & (max_diag < 0.5 * np.maximum(min_adj, 1e-9))


# ---------------------------------------------------------------------------
# 单应 / 格点排序
# ---------------------------------------------------------------------------
def _homography_dlt(src, dst):
    """4 点及以上 DLT：src,dst 均 (N,2)。返回 3x3 H 满足 dst ~ H src。"""
    src = np.asarray(src, dtype=np.float64)
    dst = np.asarray(dst, dtype=np.float64)
    n = src.shape[0]
    # Hartley 归一化
    def norm(p):
        c = p.mean(axis=0)
        d = np.sqrt(np.mean(np.sum((p - c) ** 2, axis=1)))
        s = np.sqrt(2.0) / max(d, 1e-12)
        T = np.array([[s, 0, -s * c[0]], [0, s, -s * c[1]], [0, 0, 1.0]])
        ph = (T @ np.hstack([p, np.ones((n, 1))]).T).T
        return ph[:, :2], T
    ps, Ts = norm(src)
    pd, Td = norm(dst)
    A = np.zeros((2 * n, 9), dtype=np.float64)
    for i in range(n):
        x, y = ps[i]
        u, v = pd[i]
        A[2 * i] = [-x, -y, -1, 0, 0, 0, u * x, u * y, u]
        A[2 * i + 1] = [0, 0, 0, -x, -y, -1, v * x, v * y, v]
    _, _, vt = np.linalg.svd(A)
    Hn = vt[-1].reshape(3, 3)
    H = np.linalg.inv(Td) @ Hn @ Ts
    if abs(H[2, 2]) > 1e-12:
        H = H / H[2, 2]
    return H


def _apply_h(H, pts):
    p = np.hstack([np.asarray(pts, dtype=np.float64), np.ones((len(pts), 1))])
    q = (H @ p.T).T
    return q[:, :2] / q[:, 2:3]


def _convex_hull(points):
    """Andrew 单调链凸包（返回逆时针顶点）。"""
    pts = sorted(map(tuple, np.asarray(points, dtype=np.float64)))
    if len(pts) <= 1:
        return np.array(pts)
    lower = []
    for p in pts:
        while len(lower) >= 2:
            o, a = lower[-2], lower[-1]
            if (a[0] - o[0]) * (p[1] - o[1]) - (a[1] - o[1]) * (p[0] - o[0]) <= 0:
                lower.pop()
            else:
                break
        lower.append(p)
    upper = []
    for p in reversed(pts):
        while len(upper) >= 2:
            o, a = upper[-2], upper[-1]
            if (a[0] - o[0]) * (p[1] - o[1]) - (a[1] - o[1]) * (p[0] - o[0]) <= 0:
                upper.pop()
            else:
                break
        upper.append(p)
    return np.array(lower[:-1] + upper[:-1])


def _quad_area(quad):
    q = _order_cyclic(np.asarray(quad, dtype=np.float64))
    x, y = q[:, 0], q[:, 1]
    return 0.5 * abs(np.dot(x, np.roll(y, -1)) - np.dot(y, np.roll(x, -1)))


def _order_cyclic(quad):
    c = np.mean(quad, axis=0)
    ang = np.arctan2(quad[:, 1] - c[1], quad[:, 0] - c[0])
    return quad[np.argsort(ang)]


def _best_quad_seed(pts):
    """从点集里找面积最大四边形（棋盘内角点集的 4 个角）。"""
    hull = _convex_hull(pts)
    if len(hull) < 4:
        return None
    # 局部搜索：先取凸包上等间隔 4 点，再逐点替换最大化面积
    m = len(hull)
    idx = [int(round(k * (m - 1) / 3.0)) for k in range(4)]
    idx = sorted(set(idx))
    while len(idx) < 4:
        for k in range(m):
            if k not in idx:
                idx.append(k)
                break
    idx = idx[:4]
    best_area = _quad_area(hull[idx])
    improved = True
    guard = 0
    while improved and guard < 200:
        improved = False
        guard += 1
        for slot in range(4):
            for k in range(m):
                if k in idx:
                    continue
                cand = list(idx)
                cand[slot] = k
                a = _quad_area(hull[cand])
                if a > best_area * (1.0 + 1e-9):
                    best_area = a
                    idx = cand
                    improved = True
    return hull[idx]


def _fit_lattice(img_pts, seed_img, seed_grid, cols, rows, max_iter=8):
    """用 4 组种子对应估计单应，迭代把点集分配到整数格点。

    返回 dict: count(唯一格点数), rms, assign{(row,col): point_idx}, H(image->grid)
    """
    seed_img = np.asarray(seed_img, dtype=np.float64)
    seed_grid = np.asarray(seed_grid, dtype=np.float64)
    if len(seed_img) < 4:
        return None
    H = _homography_dlt(seed_img, seed_grid)
    best = None
    for _ in range(max_iter):
        g = _apply_h(H, img_pts)
        gi = np.rint(g)
        resid = np.linalg.norm(g - gi, axis=1)
        inb = ((gi[:, 0] >= 0) & (gi[:, 0] <= cols - 1) &
               (gi[:, 1] >= 0) & (gi[:, 1] <= rows - 1) & (resid < 0.45))
        assign = {}
        for idx in np.nonzero(inb)[0]:
            key = (int(gi[idx, 1]), int(gi[idx, 0]))  # (row, col)
            if key not in assign or resid[idx] < resid[assign[key]]:
                assign[key] = int(idx)
        if len(assign) < 4:
            return best
        key_of = {idx: key for key, idx in assign.items()}
        used = np.array(sorted(key_of.keys()), dtype=np.intp)
        src = img_pts[used]
        dst = np.array([[key_of[i][1], key_of[i][0]] for i in used], dtype=np.float64)
        H2 = _homography_dlt(src, dst)
        rms = float(np.sqrt(np.mean(np.sum((_apply_h(H2, src) - dst) ** 2, axis=1))))
        if best is None or len(assign) > best["count"] or (
                len(assign) == best["count"] and rms < best["rms"]):
            best = {"count": len(assign), "rms": rms, "assign": dict(assign), "H": H2}
        H = H2
    return best


def _seed_hypotheses(seed_img, cols, rows):
    """把 4 个种子点映射到 4 个棋盘角点的所有合理假设（8 种二面体）。"""
    seed_img = _order_cyclic(np.asarray(seed_img, dtype=np.float64))
    corner_grid = np.array([[0, 0], [cols - 1, 0], [cols - 1, rows - 1],
                            [0, rows - 1]], dtype=np.float64)
    hyps = []
    for rev in (False, True):
        base = seed_img[::-1] if rev else seed_img
        for shift in range(4):
            pts = np.roll(base, shift, axis=0)
            hyps.append((pts, corner_grid))
    return hyps


# ---------------------------------------------------------------------------
# 主检测入口
# ---------------------------------------------------------------------------
def detect_corners(gray, cols, rows, rel_thresholds=(0.02, 0.004, 0.001),
                   verbose=False):
    """检测棋盘内角点。

    gray: (H,W) float 灰度图；cols/rows: 内角点列数/行数（棋盘格数分别为 +1）。
    返回 CornerDetectResult；成功时 corners 形状 (rows*cols, 2)，按行优先。
    """
    gray = np.asarray(gray, dtype=np.float64)
    h, w = gray.shape
    if cols < 2 or rows < 2:
        return CornerDetectResult(False, reason="棋盘内角点行列数非法: %dx%d" % (cols, rows),
                                  shape=(h, w))
    R = _harris_response(gray)
    if not np.isfinite(R).all() or R.max() <= 0:
        return CornerDetectResult(False, reason="图像无有效角点响应（可能为纯色/过曝）",
                                  shape=(h, w))
    peaks = _local_maxima(R, size=5)
    rr = R[peaks]
    order = np.argsort(rr)[::-1]
    peak_pts = np.argwhere(peaks)[:, ::-1].astype(np.float64)  # (x,y)
    peak_pts = peak_pts[order]
    peak_val = rr[order]
    # 对比度用宽分位数估计（棋盘可能只占画面一小块）
    contrast = float(np.percentile(gray, 99.0) - np.percentile(gray, 1.0))
    if contrast < 15.0:
        return CornerDetectResult(False, reason="图像对比度过低（%.1f），无法可靠检测棋盘" % contrast,
                                  shape=(h, w))
    target = cols * rows
    used_rel = None
    cand = None
    for rel in rel_thresholds:
        thr = rel * peak_val[0]
        keep = np.nonzero(peak_val > thr)[0]
        if keep.size < 8:
            continue
        cand = peak_pts[keep]
        used_rel = rel
        # 候选数量已达到"棋盘角点数量级"即可；过多时后续按响应强度截断
        if len(cand) >= max(8, 0.4 * target):
            break
    if cand is None or len(cand) == 0:
        return CornerDetectResult(False, reason="未检测到足够的 Harris 候选角点", shape=(h, w))
    # 响应强度截断：期望角点数量约为 (cols+1)*(rows+1)，留 5 倍余量
    max_cand = int(min(2000, max(200, 5 * (cols + 1) * (rows + 1))))
    if len(cand) > max_cand:
        cand = cand[:max_cand]
    # 用第 4 近邻距离估计棋盘格点间距（对少量噪声候选点稳健）
    d = np.linalg.norm(cand[:, None, :] - cand[None, :, :], axis=2)
    np.fill_diagonal(d, np.inf)
    kth = min(4, d.shape[1] - 1)
    d_sorted = np.sort(d, axis=1)
    spacing0 = float(np.median(d_sorted[:, kth - 1]))
    if not np.isfinite(spacing0) or spacing0 < 2.0:
        return CornerDetectResult(False, reason="棋盘格点间距估计失败（%.2f px）" % spacing0,
                                  shape=(h, w))
    refine_r = float(np.clip(0.18 * spacing0, 1.5, 5.0))
    sp = refine_subpixel(gray, cand, refine_r, iters=3)
    # 去重：低阈值下的噪声候选可能收敛到同一角点；按响应顺序贪心保留互相足够远的点
    dedup = []
    min_sep = 0.45 * spacing0
    for j in range(len(sp)):
        pj = sp[j]
        if all((pj[0] - sp[k][0]) ** 2 + (pj[1] - sp[k][1]) ** 2 >= min_sep * min_sep
               for k in dedup):
            dedup.append(j)
    kept = np.array(dedup, dtype=np.intp)
    sp = sp[kept]
    # 内角点分类
    inner_mask = _classify_inner(gray, sp, contrast, spacing=spacing0)
    inner = sp[inner_mask]
    n_inner = len(inner)
    stats = {"n_peaks": int(len(peak_pts)), "n_candidates": int(len(cand)),
             "n_inner": int(n_inner), "spacing_px": float(spacing0),
             "contrast": float(contrast),
             "threshold_rel": float(used_rel) if used_rel is not None else 0.0}
    if n_inner < 0.35 * target:
        return CornerDetectResult(False, reason="内角点候选不足（%d/%d，可能非棋盘/模糊/遮挡）"
                                  % (n_inner, target), stats=stats, shape=(h, w))
    # 二次亚像素（窗口随间距增大）
    refine_r2 = float(np.clip(0.22 * spacing0, 2.0, 8.0))
    inner = refine_subpixel(gray, inner, refine_r2, iters=2)
    # 种子四边形 + 8 种角点对应假设
    seed = _best_quad_seed(inner)
    if seed is None or len(seed) < 4:
        return CornerDetectResult(False, reason="无法从内角点估计棋盘四角（点集退化）",
                                  stats=stats, shape=(h, w))
    best = None
    for seed_img, seed_grid in _seed_hypotheses(seed, cols, rows):
        fit = _fit_lattice(inner, seed_img, seed_grid, cols, rows)
        if fit is None:
            continue
        score = (fit["count"], -fit["rms"])
        if best is None or score > (best["count"], -best["rms"]):
            best = fit
    if best is None or best["count"] < max(4, int(0.7 * target)):
        got = 0 if best is None else best["count"]
        return CornerDetectResult(False, reason="棋盘格点排序失败（内点 %d/%d）" % (got, target),
                                  stats=stats, shape=(h, w))
    if best["count"] != target:
        return CornerDetectResult(False, reason="棋盘内角点不完整（%d/%d，可能超出画面或被遮挡）"
                                  % (best["count"], target), stats=stats, shape=(h, w))
    # 按 (row,col) 取出并规范化为"图像左上角为原点、行优先"
    assign = best["assign"]
    grid_pts = np.zeros((rows, cols, 2), dtype=np.float64)
    for r in range(rows):
        for c in range(cols):
            grid_pts[r, c] = inner[assign[(r, c)]]
    grid_pts = _canonicalize_grid(grid_pts)
    # 用格点间距估计局部棋盘尺度，再做一次基于点对称的高精度亚像素细化
    adj = np.concatenate([
        np.linalg.norm(np.diff(grid_pts, axis=1), axis=2).ravel(),
        np.linalg.norm(np.diff(grid_pts, axis=0), axis=2).ravel()])
    grid_spacing = float(np.median(adj)) if adj.size else spacing0
    grid_pts = refine_subpixel_symmetry(gray, grid_pts.reshape(-1, 2),
                                        grid_spacing, iters=8)
    grid_pts = grid_pts.reshape(rows, cols, 2)
    corners = grid_pts.reshape(-1, 2)
    stats["grid_spacing_px"] = grid_spacing
    # 终值 RMS（重拟合，便于报告检测质量）
    obj_ij = np.array([[(c, r) for c in range(cols)] for r in range(rows)],
                      dtype=np.float64).reshape(-1, 2)
    H = _homography_dlt(corners, obj_ij)
    pred = _apply_h(H, corners)
    rms = float(np.sqrt(np.mean(np.sum((pred - obj_ij) ** 2, axis=1))))
    stats["lattice_rms_cells"] = rms
    stats["refine_radius_px"] = refine_r2
    return CornerDetectResult(True, corners=corners, stats=stats, shape=(h, w))


def _canonicalize_grid(grid_pts):
    """把 (rows,cols,2) 格点重排为规整坐标系。

    选择图像中 y 最小（再 x 最小）的棋盘角作为原点 (0,0)；列轴指向同一行上
    的相邻角，行轴指向同一列上的相邻角（保持 rows x cols 维度不变）。
    该规范化只影响棋盘坐标系选择，不影响内参。
    """
    rows, cols = grid_pts.shape[0], grid_pts.shape[1]
    keys = [(0, 0), (0, cols - 1), (rows - 1, 0), (rows - 1, cols - 1)]

    def pos(k):
        return grid_pts[k[0], k[1]]

    origin_key = min(keys, key=lambda k: (round(float(pos(k)[1]), 6), float(pos(k)[0])))
    adj_col_key = None
    adj_row_key = None
    for k in keys:
        if k == origin_key:
            continue
        if k[0] == origin_key[0]:
            adj_col_key = k
        elif k[1] == origin_key[1]:
            adj_row_key = k
    if adj_col_key is None or adj_row_key is None:
        # 退化（理论上不会发生）：直接返回原顺序
        return grid_pts
    drow = 0 if adj_row_key[0] == origin_key[0] else (1 if adj_row_key[0] > origin_key[0] else -1)
    dcol = 0 if adj_col_key[1] == origin_key[1] else (1 if adj_col_key[1] > origin_key[1] else -1)
    new_grid = np.zeros_like(grid_pts)
    for r in range(rows):
        for c in range(cols):
            rowp = (r - origin_key[0]) * drow
            colp = (c - origin_key[1]) * dcol
            new_grid[rowp, colp] = grid_pts[r, c]
    return new_grid


def detect_corners_from_file(path, cols, rows, allow_pillow=True):
    """从 PNG 文件检测棋盘内角点。返回 CornerDetectResult。"""
    try:
        gray = pngio.imread_gray(path, allow_pillow=allow_pillow)
    except Exception as e:  # 文件缺失/格式不支持 → 明确原因
        return CornerDetectResult(False, reason="图像读取失败: %s" % e)
    try:
        return detect_corners(gray, cols, rows)
    except Exception as e:
        return CornerDetectResult(False, reason="角点检测异常: %s" % e)
