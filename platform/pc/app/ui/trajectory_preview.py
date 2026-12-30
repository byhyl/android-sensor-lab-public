"""Read and display the Android trajectory CSV without mixing coordinate frames."""

from __future__ import annotations

import csv
import math
from pathlib import Path

from PySide6.QtCore import QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QPainter, QPainterPath, QPen
from PySide6.QtWidgets import QWidget

from .theme import colors

FRAMES = {"enu": "局部东-北坐标（ENU）", "initial_heading": "起点相对坐标"}
SERIES = {"estimated", "gnss", "before_anchor"}


def read_trajectory(path: Path) -> dict[tuple[str, str, str], dict[str, list[tuple[float, float]]]]:
    if path.stat().st_size > 30 * 1024 * 1024:
        raise ValueError("轨迹 CSV 超过 30 MB")
    groups: dict[tuple[str, str, str], dict[str, list[tuple[float, float]]]] = {}
    with path.open(encoding="utf-8-sig", newline="") as source:
        reader = csv.DictReader(source)
        if not {"frame", "series", "x_m", "y_m"}.issubset(reader.fieldnames or ()):
            raise ValueError("请选择 SensorLab 导出的轨迹 CSV")
        for row in reader:
            frame, series = row["frame"], row["series"]
            if frame not in FRAMES or series not in SERIES:
                continue
            try:
                x, y = float(row["x_m"]), float(row["y_m"])
            except (TypeError, ValueError):
                continue
            if not all(math.isfinite(value) and abs(value) <= 40_000_000 for value in (x, y)):
                continue
            origin = (row.get("origin_lat_deg", ""), row.get("origin_lon_deg", "")) if frame == "enu" else ("", "")
            groups.setdefault((frame, *origin), {}).setdefault(series, []).append((x, y))
    if not groups:
        raise ValueError("轨迹文件没有可用点")
    return groups


class TrajectoryView(QWidget):
    def __init__(self, parent=None, *, illustration=False):
        super().__init__(parent)
        self.series: dict[str, list[tuple[float, float]]] = {}
        self.illustration = illustration
        self.setMinimumHeight(185)
        self.setAccessibleName("轨迹图")
        if illustration:
            self.series = {"estimated": [(0, 0), (0.8, 0.22), (2, 0.05), (3, 1.2),
                                         (3.8, 1.8), (5.5, 1.42), (6.2, 2.5), (7.1, 2.85),
                                         (8, 3.9), (9.4, 4), (10.2, 4.6)]}

    def set_series(self, series):
        self.series = series
        self.update()

    def paintEvent(self, event):
        theme = colors(self)
        painter = QPainter(self)
        painter.setRenderHint(QPainter.Antialiasing)
        rect = QRectF(self.rect()).adjusted(1, 1, -1, -1)
        painter.setPen(QColor(theme["line"]))
        painter.setBrush(QColor(theme["map"]))
        painter.drawRoundedRect(rect, 13, 13)
        interior = rect.adjusted(23, 19, -23, -22)
        painter.setPen(QPen(QColor(theme["grid"]), 1))
        for branch in range(1, 10):
            x = interior.left() + branch * interior.width() / 10
            painter.drawLine(QPointF(x, interior.top()), QPointF(x, interior.bottom()))
        for branch in range(1, 6):
            y = interior.top() + branch * interior.height() / 6
            painter.drawLine(QPointF(interior.left(), y), QPointF(interior.right(), y))
        all_points = [point for sequence in self.series.values() for point in sequence]
        if not all_points:
            painter.setPen(QColor(theme["muted"]))
            painter.drawText(interior, Qt.AlignCenter, "选择数据集或打开轨迹 CSV")
            return
        xs, ys = zip(*all_points)
        center_x = (min(xs) + max(xs)) / 2
        center_y = (min(ys) + max(ys)) / 2
        scale = min(interior.width() * .9 / max(max(xs) - min(xs), 1),
                    interior.height() * .88 / max(max(ys) - min(ys), 1))

        def screen(point):
            x, y = point
            return interior.center() + QPointF((x - center_x) * scale, -(y - center_y) * scale)

        for name, points in self.series.items():
            if not points:
                continue
            ink = QColor("#178373" if name == "gnss" else theme["accent"])
            if name == "gnss":
                painter.setPen(Qt.NoPen)
                painter.setBrush(ink)
                for point in points:
                    painter.drawEllipse(screen(point), 2.4, 2.4)
                continue
            path = QPainterPath(screen(points[0]))
            for point in points[1:]:
                path.lineTo(screen(point))
            painter.setBrush(Qt.NoBrush)
            painter.setPen(QPen(ink, 3, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
            painter.drawPath(path)
            painter.setBrush(QColor(theme["panel"]))
            painter.drawEllipse(screen(points[0]), 4, 4)
            painter.setBrush(ink)
            painter.drawEllipse(screen(points[-1]), 4, 4)
        if not self.illustration:
            painter.setPen(QColor(theme["muted"]))
            painter.drawText(rect.adjusted(10, 0, -12, -6), Qt.AlignBottom | Qt.AlignRight, "单位：米")
