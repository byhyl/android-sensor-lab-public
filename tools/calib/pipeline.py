# -*- coding: utf-8 -*-
"""标定流水线 CLI：读取 App 采集数据集 -> 输出 sensorlab.calibration/v1 JSON。

用法：
    python tools/calib/pipeline.py --dataset <数据集目录> --out <calibration.json>
    python tools/calib/pipeline.py --dataset DS_x --out out/cal.json --board 9x6:25.0
    python tools/calib/pipeline.py --dataset DS_x --out out/cal.json --board 9x6 --square-mm 25

数据格式（输入/输出）严格遵循仓库根目录 CALIBRATION_FORMAT.md：
- 输入：<dataset>/capture_manifest.json + images/*.png (+ imu.csv 可选)；
- 输出：schema = "sensorlab.calibration/v1"，含各相机内参、多摄相对外参、
  IMU-相机手眼旋转、杆臂 unavailable、每帧角点与棋盘位姿、失败图像原因。

约束：
- 纯 numpy 实现（不依赖 OpenCV）；PNG 由 pngio 自实现编解码；
- 无法计算的量置 null 并在 notes 说明，不填占位值；
- 相机↔GNSS 杆臂永远输出 unavailable + 原因（需物理测量，禁止几何假设）。

退出码：0 = 已输出 JSON（即使部分相机无效）；2 = 数据集/manifest 无法读取。
"""
from __future__ import annotations

import argparse
import datetime as _dt
import json
import os
import sys
import traceback

import numpy as np

# 允许以脚本方式直接运行（python tools/calib/pipeline.py）
_HERE = os.path.dirname(os.path.abspath(__file__))
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

import checkerboard  # noqa: E402
import handeye  # noqa: E402
import stereo  # noqa: E402
import zhang  # noqa: E402

SCHEMA_OUT = "sensorlab.calibration/v1"
SCHEMA_CAPTURE = "sensorlab.calib_capture/v1"
TOOL_NAME = "SensorLab PC Calibration v1 (numpy-only)"
MIN_VALID_IMAGES = 3


class PipelineError(Exception):
    """数据集级致命错误（退出码 2）。"""


def _log(verbose, msg):
    if verbose:
        print(msg, flush=True)


def _round(x, nd=6):
    if x is None:
        return None
    try:
        v = float(x)
    except (TypeError, ValueError):
        return None
    if not np.isfinite(v):
        return None
    r = round(v, nd)
    if r == 0.0:
        r = 0.0
    return r


def _round_vec(v, nd=6):
    if v is None:
        return None
    return [_round(x, nd) for x in np.asarray(v).ravel().tolist()]


def _iso_utc(millis):
    try:
        return _dt.datetime.fromtimestamp(millis / 1000.0, _dt.timezone.utc) \
            .strftime("%Y-%m-%dT%H:%M:%SZ")
    except Exception:
        return None


# ---------------------------------------------------------------------------
# manifest / 数据集读取
# ---------------------------------------------------------------------------
def parse_board_arg(board_arg, square_mm=None):
    """解析 --board：支持 "9x6"、"9x6:25.0"、"9x6@25.0" 形式。"""
    if not board_arg:
        return None
    s = str(board_arg).strip().lower().replace("×", "x").replace("*", "x")
    sq = square_mm
    for sep in (":", "@", ","):
        if sep in s:
            s, extra = s.split(sep, 1)
            try:
                sq = float(extra)
            except ValueError:
                raise PipelineError("--board 中方格边长解析失败: %r" % extra)
            break
    parts = [p for p in s.replace(" ", "").split("x") if p]
    if len(parts) != 2:
        raise PipelineError("--board 格式应为 列x行，例如 9x6:25.0，收到 %r" % board_arg)
    try:
        cols, rows = int(parts[0]), int(parts[1])
    except ValueError:
        raise PipelineError("--board 行列数解析失败: %r" % board_arg)
    if cols < 2 or rows < 2:
        raise PipelineError("--board 行列数非法: %dx%d" % (cols, rows))
    return {"cols": cols, "rows": rows, "square_mm": sq}


def load_manifest(dataset_dir):
    path = os.path.join(dataset_dir, "capture_manifest.json")
    if not os.path.isfile(path):
        raise PipelineError("数据集缺少 capture_manifest.json: %s" % path)
    try:
        with open(path, "r", encoding="utf-8") as f:
            manifest = json.load(f)
    except Exception as e:
        raise PipelineError("capture_manifest.json 读取失败: %s" % e)
    if not isinstance(manifest, dict):
        raise PipelineError("capture_manifest.json 根节点不是对象")
    schema = manifest.get("schema")
    if schema != SCHEMA_CAPTURE:
        raise PipelineError("不支持的采集 schema: %r（期望 %s）" % (schema, SCHEMA_CAPTURE))
    images = manifest.get("images")
    if not isinstance(images, list) or not images:
        raise PipelineError("capture_manifest.json 缺少 images 列表")
    return manifest


def _dataset_path(dataset_dir, rel):
    rel = str(rel).replace("\\", "/")
    return os.path.join(dataset_dir, *rel.split("/"))


def resolve_board(manifest, board_override):
    """确定棋盘行列数与方格边长（米）；返回 (cols, rows, square_m, notes)。"""
    notes = []
    mb = manifest.get("board") or {}
    cols = mb.get("cols")
    rows = mb.get("rows")
    square_mm = mb.get("square_size_mm")
    if board_override:
        if board_override.get("cols"):
            cols = board_override["cols"]
        if board_override.get("rows"):
            rows = board_override["rows"]
        if board_override.get("square_mm") is not None:
            square_mm = board_override["square_mm"]
        notes.append("棋盘参数被命令行 --board 覆盖为 %sx%s（方格 %s mm）" % (cols, rows, square_mm))
    try:
        cols = int(cols)
        rows = int(rows)
        square_mm = float(square_mm)
    except (TypeError, ValueError):
        raise PipelineError("棋盘参数非法（cols=%r rows=%r square_size_mm=%r）"
                            % (cols, rows, square_mm))
    if cols < 2 or rows < 2:
        raise PipelineError("棋盘内角点行列数非法: %dx%d" % (cols, rows))
    if square_mm <= 0 or square_mm > 1000:
        raise PipelineError("棋盘方格边长非法: %s mm" % square_mm)
    return cols, rows, square_mm / 1000.0, notes


def _camera_ids(manifest):
    ids = manifest.get("camera_ids")
    if isinstance(ids, list) and ids:
        return [str(x) for x in ids]
    # 退化：从 images 推断
    ids = []
    for im in manifest.get("images", []):
        cid = str(im.get("camera_id"))
        if cid not in ids:
            ids.append(cid)
    return ids


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------
def run_pipeline(dataset_dir, out_path=None, board_override=None,
                 verbose=True, max_images=None):
    """执行完整标定流水线，返回 calibration dict（同时写 out_path）。"""
    notes = []
    manifest = load_manifest(dataset_dir)
    cols, rows, square_m, board_notes = resolve_board(manifest, board_override)
    notes.extend(board_notes)
    camera_ids = _camera_ids(manifest)
    if not camera_ids:
        raise PipelineError("数据集中没有相机（camera_ids 为空且 images 缺失）")
    obj = zhang.board_object_points(cols, rows, square_m)
    _log(verbose, "[pipeline] 数据集: %s" % dataset_dir)
    _log(verbose, "[pipeline] 相机: %s；棋盘内角点 %dx%d，方格 %.2f mm"
         % (", ".join(camera_ids), cols, rows, square_m * 1000.0))

    images_meta = manifest.get("images") or []
    if max_images:
        images_meta = images_meta[:max_images]
    # 按相机分组（保持 manifest 顺序）
    by_camera = {cid: [] for cid in camera_ids}
    for idx, im in enumerate(images_meta):
        cid = str(im.get("camera_id"))
        if cid not in by_camera:
            by_camera[cid] = []
            camera_ids.append(cid)
        by_camera[cid].append((idx, im))

    # 1) 角点检测（每张图只做一次）
    detections = {}  # file_rel -> {"ok", "corners", "reason", "width", "height"}
    total_images = sum(len(v) for v in by_camera.values())
    done = 0
    for cid in camera_ids:
        for idx, im in by_camera[cid]:
            rel = im.get("file")
            done += 1
            if not rel:
                detections[str(rel)] = {"ok": False, "reason": "manifest 中图像缺少 file 字段",
                                        "width": None, "height": None}
                continue
            abs_path = _dataset_path(dataset_dir, rel)
            _log(verbose, "[detect] (%d/%d) %s" % (done, total_images, rel))
            try:
                info = checkerboard.pngio.read_png(abs_path)
                w = int(info["width"])
                h = int(info["height"])
            except Exception as e:
                detections[rel] = {"ok": False, "reason": "图像读取失败: %s" % e,
                                   "width": None, "height": None}
                continue
            res = checkerboard.detect_corners_from_file(abs_path, cols, rows)
            detections[rel] = {"ok": res.ok, "reason": res.reason,
                               "corners": res.corners if res.ok else None,
                               "width": w, "height": h,
                               "stats": res.stats if res.ok else {}}
            if verbose:
                if res.ok:
                    _log(verbose, "  OK 角点 %d 个，格点残差 %.3f cell"
                         % (len(res.corners), res.stats.get("lattice_rms_cells", float("nan"))))
                else:
                    _log(verbose, "  FAIL %s" % res.reason)

    # 2) 每相机内参
    intrinsics = {}
    camera_est = {}
    per_camera_images = {cid: [] for cid in camera_ids}
    for cid in camera_ids:
        views = []
        view_files = []
        img_size = None
        for idx, im in by_camera.get(cid, []):
            rel = im.get("file")
            det = detections.get(rel)
            if not det or not det["ok"]:
                continue
            if img_size is None:
                img_size = (det["width"], det["height"])
            if len(det["corners"]) != len(obj):
                continue
            views.append({"obj": obj, "uv": det["corners"], "file": rel})
            view_files.append(rel)
        cam_meta = (manifest.get("cameras") or {}).get(str(cid)) or {}
        if img_size is None:
            aa = cam_meta.get("active_array")
            if isinstance(aa, list) and len(aa) >= 2:
                img_size = (int(aa[0]), int(aa[1]))
            else:
                img_size = (1, 1)
        _log(verbose, "[calib] 相机 %s：有效帧 %d/%d" %
             (cid, len(views), len(by_camera.get(cid, []))))
        try:
            cal = zhang.calibrate(views, img_size, verbose=False)
        except Exception as e:
            cal = {"valid": False, "num_images": len(views), "num_points": 0,
                   "notes": ["内参标定异常: %s" % e], "rms": None}
        camera_est[cid] = (cal, views, view_files)
        entries_notes = list(cal.get("notes") or [])
        if not cal.get("valid"):
            entries_notes.append("相机 %s 内参无效：%s" %
                                 (cid, "；".join(entries_notes) if entries_notes else "未知原因"))
            intrinsics[cid] = {
                "width": int(img_size[0]), "height": int(img_size[1]),
                "fx": None, "fy": None, "cx": None, "cy": None, "skew": None,
                "distortion_model": "brown_conrady",
                "k1": None, "k2": None, "p1": None, "p2": None, "k3": None,
                "rms_reprojection_px": None, "num_images": int(cal.get("num_images", 0)),
                "num_points": int(cal.get("num_points", 0)), "valid": False,
                "notes": entries_notes,
            }
            continue
        K = cal["K"]
        dist = cal["dist"]
        hard_fail = 0
        for rel in view_files:
            det = detections.get(rel)
            if det and det.get("ok"):
                hard_fail += 0
        intrinsics[cid] = {
            "width": int(img_size[0]), "height": int(img_size[1]),
            "fx": _round(K[0, 0], 6), "fy": _round(K[1, 1], 6),
            "cx": _round(K[0, 2], 6), "cy": _round(K[1, 2], 6),
            "skew": 0.0,
            "distortion_model": "brown_conrady",
            "k1": _round(dist["k1"], 8), "k2": _round(dist["k2"], 8),
            "p1": _round(dist["p1"], 8), "p2": _round(dist["p2"], 8),
            "k3": _round(dist["k3"], 8),
            "rms_reprojection_px": _round(cal["rms"], 5),
            "num_images": int(cal["num_images"]),
            "num_points": int(cal["num_points"]),
            "valid": True,
            "notes": entries_notes,
        }

    # 3) 每帧图像条目（角点 + 棋盘位姿 + 单帧 RMS）
    images_out = []
    for cid in camera_ids:
        cal, views, view_files = camera_est.get(cid, ({"valid": False, "poses": []}, [], []))
        if cal.get("valid") and cal.get("poses"):
            K = cal["K"]
            dist = cal["dist"]
            for vi, rel in enumerate(view_files):
                if vi >= len(cal["poses"]):
                    break
                R = cal["poses"][vi]["R"]
                t = cal["poses"][vi]["t"]
                det = detections.get(rel) or {}
                images_out.append({
                    "file": rel,
                    "camera_id": cid,
                    "corners_2d": [[_round(p[0], 4), _round(p[1], 4)]
                                   for p in np.asarray(det.get("corners")).tolist()],
                    "board_R": _round_vec(R.ravel(), 6),
                    "board_t_m": _round_vec(t.ravel(), 6),
                    "rms_px": _round(cal["poses"][vi]["rms_px"], 5),
                })
        else:
            for idx, im in by_camera.get(cid, []):
                rel = im.get("file")
                det = detections.get(rel)
                if det and det["ok"]:
                    images_out.append({"file": rel, "camera_id": cid,
                                       "valid": False,
                                       "reason": "相机内参无效，无法求解本帧棋盘位姿"})
                    continue
                images_out.append({"file": rel, "camera_id": cid, "valid": False,
                                   "reason": (det or {}).get("reason", "未知原因")})
    # 失败帧（有效相机下检测失败的）补入
    listed = set(e["file"] for e in images_out)
    for cid in camera_ids:
        for idx, im in by_camera.get(cid, []):
            rel = im.get("file")
            if rel in listed:
                continue
            det = detections.get(rel) or {}
            images_out.append({"file": rel, "camera_id": cid, "valid": False,
                               "reason": det.get("reason", "未知原因")})
    n_fail = sum(1 for e in images_out if not e.get("corners_2d"))
    if n_fail:
        notes.append("共 %d 张图像检测失败/无位姿，原因已写入 images[] 条目。" % n_fail)

    # 4) 多摄相对外参
    inter_camera = []
    pairing = manifest.get("pairing") or {}
    mode = str(pairing.get("mode") or "single_camera")
    pairs_meta = pairing.get("pairs") or []
    if mode != "single_camera" and len(camera_ids) >= 2:
        if not pairs_meta:
            notes.append("pairing.mode=%s 但未提供 pairing.pairs，无法求多摄外参。" % mode)
        for i in range(len(camera_ids)):
            for j in range(i + 1, len(camera_ids)):
                c0, c1 = camera_ids[i], camera_ids[j]
                cal0, _, _ = camera_est.get(c0, ({}, [], []))
                cal1, _, _ = camera_est.get(c1, ({}, [], []))
                method = ("simultaneous_board" if mode in ("simultaneous", "simultaneous_board")
                          else "sequential_static")
                if not (cal0.get("valid") and cal1.get("valid")):
                    inter_camera.append({
                        "from": c0, "to": c1, "R": None, "t_m": None, "rms_px": None,
                        "method": method, "valid": False,
                        "notes": ["相机内参无效，无法求相对外参"]})
                    continue
                pair_obs = []
                skipped = 0
                for pair in pairs_meta:
                    pimgs = pair.get("images") or {}
                    f0 = pimgs.get(c0) or pimgs.get(str(c0))
                    f1 = pimgs.get(c1) or pimgs.get(str(c1))
                    if not f0 or not f1:
                        skipped += 1
                        continue
                    d0 = detections.get(f0)
                    d1 = detections.get(f1)
                    if not (d0 and d0["ok"] and d1 and d1["ok"]):
                        skipped += 1
                        continue
                    pair_obs.append({"uv0": d0["corners"], "uv1": d1["corners"],
                                     "rows": rows, "cols": cols})
                _log(verbose, "[stereo] %s<->%s：有效图像对 %d 对（跳过 %d）"
                     % (c0, c1, len(pair_obs), skipped))
                try:
                    res = stereo.estimate_relative_pose(
                        pair_obs, cal0["K"], cal0["dist"], cal1["K"], cal1["dist"],
                        obj, mode=method)
                except Exception as e:
                    res = {"valid": False, "notes": ["相对外参求解异常: %s" % e]}
                st_notes = list(res.get("notes") or [])
                if skipped:
                    st_notes.append("%d 对图像因检测失败/缺图被跳过。" % skipped)
                if res.get("valid"):
                    inter_camera.append({
                        "from": c0, "to": c1,
                        "R": _round_vec(np.asarray(res["R"]).ravel(), 6),
                        "t_m": _round_vec(res["t"], 6),
                        "rms_px": _round(res["rms_px"], 5),
                        "method": res["method"], "valid": True,
                        "notes": st_notes,
                        "num_pairs": int(res.get("num_pairs", 0)),
                        "symmetry": res.get("symmetry"),
                    })
                else:
                    inter_camera.append({
                        "from": c0, "to": c1, "R": None, "t_m": None, "rms_px": None,
                        "method": method, "valid": False, "notes": st_notes})
    # 5) IMU-相机手眼旋转
    imu_to_camera = []
    imu_info = manifest.get("imu") or {}
    imu_path = None
    if imu_info.get("file"):
        imu_path = _dataset_path(dataset_dir, imu_info["file"])
    else:
        cand = os.path.join(dataset_dir, "imu.csv")
        if os.path.isfile(cand):
            imu_path = cand
    imu = handeye.load_imu_csv(imu_path)
    if not imu.get("ok"):
        notes.append("IMU 数据不可用：%s" % imu.get("reason", "未知原因"))
    else:
        notes.append("imu.csv 语义（App 采集约定）：timestamp_ns 为陀螺事件时间；"
                     "加速度列为零阶保持的最近一次加速度采样；两传感器不保证逐样本对齐。"
                     "手眼标定只使用陀螺三列（%d/%d 行含有效陀螺数据）。"
                     % (imu.get("rows_gyro", 0), imu.get("rows_total", 0)))
    timestamp_notes = []
    for cid in camera_ids:
        cal, views, view_files = camera_est.get(cid, ({}, [], []))
        if not cal.get("valid") or not views:
            continue
        try:
            poses = [(p["R"], p["t"]) for p in cal.get("poses", [])]
            # 时间戳与位姿顺序一致（均为成功检测帧顺序）
            ts = []
            for rel in view_files:
                meta = None
                for idx, im in by_camera.get(cid, []):
                    if im.get("file") == rel:
                        meta = im
                        break
                ts.append(meta.get("sensor_timestamp_ns") if meta else None)
            missing_ts = sum(1 for x in ts if x is None)
            if missing_ts:
                timestamp_notes.append(
                    "相机 %s 有 %d 帧缺少 sensor_timestamp_ns，手眼可用帧减少。" % (cid, missing_ts))
            res = handeye.calibrate_rotation(
                poses, ts, imu, camera_id=cid,
                rows=rows, cols=cols, square_m=square_m)
        except Exception as e:
            res = {"valid": False, "R": None, "rms_deg": None,
                   "method": "hand_eye_rotation_tsai_lenz", "translation_valid": False,
                   "notes": ["手眼求解异常: %s" % e]}
        he_notes = list(res.get("notes") or [])
        if res.get("valid"):
            imu_to_camera.append({
                "camera_id": cid,
                "R": _round_vec(np.asarray(res["R"]).ravel(), 6),
                "t_m": None,
                "rms_deg": _round(res["rms_deg"], 4),
                "method": "hand_eye_rotation_tsai_lenz",
                "translation_valid": False,
                "valid": True,
                "notes": he_notes,
                "num_pairs": int(res.get("num_pairs", 0)),
            })
        else:
            imu_to_camera.append({
                "camera_id": cid, "R": None, "t_m": None, "rms_deg": None,
                "method": "hand_eye_rotation_tsai_lenz",
                "translation_valid": False, "valid": False, "notes": he_notes})
    notes.extend(timestamp_notes)

    # 6) 杆臂：恒为 unavailable（公共 API 不暴露，需物理测量）
    lever_arm = {
        "camera_to_gnss": {
            "status": "unavailable",
            "value_m": None,
            "reason": "Camera2/GNSS 公共 API 不暴露相机光心与 GNSS 天线相位中心之间的杆臂；"
                      "需物理测量（钢尺/全站仪）后手工录入。PC 流水线不做任何几何假设替代。",
        }
    }

    # 7) 汇总输出
    now_ms = int(_dt.datetime.now(_dt.timezone.utc).timestamp() * 1000)
    board_meta = {"cols": cols, "rows": rows,
                  "square_size_mm": _round(square_m * 1000.0, 6)}
    out = {
        "schema": SCHEMA_OUT,
        "generated_utc_millis": now_ms,
        "generated_utc_iso": _iso_utc(now_ms),
        "tool": TOOL_NAME,
        "source_dataset": str(manifest.get("dataset_id") or os.path.basename(
            os.path.normpath(dataset_dir))),
        "device": manifest.get("device") or {},
        "board": board_meta,
        "intrinsics": intrinsics,
        "extrinsics": {"inter_camera": inter_camera,
                       "imu_to_camera": imu_to_camera},
        "lever_arm": lever_arm,
        "images": images_out,
        "notes": notes,
    }
    if out_path:
        out_dir = os.path.dirname(os.path.abspath(out_path))
        if out_dir and not os.path.isdir(out_dir):
            os.makedirs(out_dir, exist_ok=True)
        with open(out_path, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
        _log(verbose, "[pipeline] 已写入 %s" % out_path)
    return out


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------
def build_argparser():
    ap = argparse.ArgumentParser(
        description="SensorLab 标定流水线（纯 numpy）：数据集 -> calibration.json",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter)
    ap.add_argument("--dataset", required=True, help="标定数据集目录（含 capture_manifest.json）")
    ap.add_argument("--out", required=True, help="输出 calibration.json 路径")
    ap.add_argument("--board", default=None,
                    help="可选棋盘覆盖：\"列x行\" 或 \"列x行:方格mm\"，如 9x6:25.0")
    ap.add_argument("--square-mm", type=float, default=None, dest="square_mm",
                    help="可选棋盘方格边长（毫米），覆盖 manifest")
    ap.add_argument("--max-images", type=int, default=None, dest="max_images",
                    help="最多处理前 N 张图像（调试用）")
    ap.add_argument("--quiet", action="store_true", help="仅输出最终摘要")
    ap.add_argument("--strict", action="store_true", help="无有效相机内参时返回退出码 1，仍保留诊断 JSON")
    return ap


def main(argv=None):
    args = build_argparser().parse_args(argv)
    try:
        board_override = parse_board_arg(args.board, args.square_mm)
        if board_override is None and args.square_mm is not None:
            board_override = {"square_mm": args.square_mm}
        out = run_pipeline(args.dataset, args.out, board_override=board_override,
                           verbose=not args.quiet, max_images=args.max_images)
    except PipelineError as e:
        print("错误: %s" % e, file=sys.stderr)
        return 2
    except Exception:
        print("未预期错误:", file=sys.stderr)
        traceback.print_exc()
        return 2
    # 摘要
    n_cam_ok = sum(1 for v in out["intrinsics"].values() if v.get("valid"))
    n_cam = len(out["intrinsics"])
    print("完成：%d/%d 相机内参有效；图像条目 %d 条；多摄外参 %d 条；手眼 %d 条"
          % (n_cam_ok, n_cam, len(out["images"]),
             len(out["extrinsics"]["inter_camera"]),
             len(out["extrinsics"]["imu_to_camera"])))
    for cid, v in out["intrinsics"].items():
        if v.get("valid"):
            print("  相机 %s: fx=%.2f fy=%.2f cx=%.2f cy=%.2f rms=%.4f px (%d 帧 / %d 点)"
                  % (cid, v["fx"], v["fy"], v["cx"], v["cy"],
                     v["rms_reprojection_px"], v["num_images"], v["num_points"]))
        else:
            print("  相机 %s: 无效（%s）" % (cid, "；".join(v.get("notes") or [])))
    for e in out["extrinsics"]["inter_camera"]:
        if e.get("valid"):
            print("  多摄 %s->%s: rms=%.4f px，方法 %s"
                  % (e["from"], e["to"], e["rms_px"], e["method"]))
        else:
            print("  多摄 %s->%s: 无效（%s）"
                  % (e["from"], e["to"], "；".join(e.get("notes") or [])))
    for e in out["extrinsics"]["imu_to_camera"]:
        if e.get("valid"):
            print("  手眼 相机%s: rms=%.3f°（平移不可观）" % (e["camera_id"], e["rms_deg"]))
        else:
            print("  手眼 相机%s: 无效（%s）"
                  % (e["camera_id"], "；".join(e.get("notes") or [])))
    print("杆臂: %s（%s）" % (out["lever_arm"]["camera_to_gnss"]["status"],
                             out["lever_arm"]["camera_to_gnss"]["reason"][:40] + "..."))
    return 1 if args.strict and n_cam_ok == 0 else 0


if __name__ == "__main__":
    sys.exit(main())
