"""Interactive OpenStreetMap preview for anchored SensorLab trajectories."""

from __future__ import annotations

import math

from PySide6.QtCore import QPointF, QRectF, QTimer, Qt, QUrl, Signal
from PySide6.QtGui import QColor, QImage, QPainter, QPainterPath, QPen
from PySide6.QtNetwork import QNetworkAccessManager, QNetworkDiskCache, QNetworkReply, QNetworkRequest
from PySide6.QtWidgets import QWidget

from ..config import config_dir
from .theme import colors


def enu_to_map(lat: float, lon: float, east: float, north: float) -> tuple[float, float]:
    """WGS84 tangent plane to normalized Web Mercator, matching the Android inverse."""
    phi, lam = math.radians(lat), math.radians(lon)
    a, e2 = 6378137.0, 0.0066943799901413165
    sp, cp, sl, cl = math.sin(phi), math.cos(phi), math.sin(lam), math.cos(lam)
    radius = a / math.sqrt(1 - e2 * sp * sp)
    x = radius * cp * cl - east * sl - north * sp * cl
    y = radius * cp * sl + east * cl - north * sp * sl
    z = radius * (1 - e2) * sp + north * cp
    horizontal = math.hypot(x, y)
    geo_phi = math.atan2(z, horizontal * (1 - e2))
    for _ in range(10):
        sine = math.sin(geo_phi)
        n = a / math.sqrt(1 - e2 * sine * sine)
        geo_phi = math.atan2(z + e2 * n * sine, horizontal)
    geo_phi = min(1.48442222975, max(-1.48442222975, geo_phi))
    return (math.atan2(y, x) / (2 * math.pi) + .5) % 1, .5 - math.asinh(math.tan(geo_phi)) / (2 * math.pi)


class OsmTrajectory(QWidget):
    status = Signal(str)

    def __init__(self, parent=None):
        super().__init__(parent)
        self.setMinimumHeight(185)
        self.setAccessibleName("OpenStreetMap 轨迹图")
        self.manager = QNetworkAccessManager(self)
        self.disk = QNetworkDiskCache(self.manager)
        self.disk.setCacheDirectory(str(config_dir() / "osm-tiles"))
        self.disk.setMaximumCacheSize(24 * 1024 * 1024)
        self.manager.setCache(self.disk)
        self.series = {}
        self.center = (.5, .5)
        self.zoom = 16
        self.drag = None
        self.tiles = {}
        self.pending = {}
        self.failed = set()
        self.timer = QTimer(self)
        self.timer.setSingleShot(True)
        self.timer.timeout.connect(self._load)

    def set_track(self, lat, lon, series):
        self.series = {name: [enu_to_map(lat, lon, x, y) for x, y in points] for name, points in series.items()}
        self.failed.clear()
        self.recenter()

    def recenter(self):
        points = [point for series in self.series.values() for point in series]
        if not points:
            return
        anchor = points[0][0]
        xs = [self._wrapped(x - anchor) for x, _ in points]
        ys = [y for _, y in points]
        self.center = ((anchor + (min(xs) + max(xs)) / 2) % 1, (min(ys) + max(ys)) / 2)
        extent = max(max(xs) - min(xs), max(ys) - min(ys), 1e-7)
        self.zoom = min(18, max(3, int(math.log2(max(180, min(self.width(), self.height()) * .78) / (256 * extent)))))
        self._changed()

    def zoom_by(self, amount):
        self.zoom = min(19, max(3, self.zoom + amount))
        self._changed()

    def _changed(self):
        self.update()
        if self.isVisible() and self.series:
            self.timer.start(170)

    @staticmethod
    def _wrapped(delta):
        return (delta + .5) % 1 - .5

    def _viewport(self):
        count = 1 << self.zoom
        left = self.center[0] * count - self.width() / 512
        top = self.center[1] * count - self.height() / 512
        for y in range(max(0, math.floor(top)), min(count, math.floor(top + self.height() / 256) + 1)):
            for x in range(math.floor(left), math.floor(left + self.width() / 256) + 1):
                yield (self.zoom, x % count, y), QRectF((x - left) * 256, (y - top) * 256, 256, 256)

    def _load(self):
        if not self.isVisible() or not self.series:
            return
        visible = {key for key, _ in self._viewport()}
        self.failed.intersection_update(visible)
        for key, reply in list(self.pending.items()):
            if key not in visible:
                self.pending.pop(key)
                reply.abort()
        for key in visible - self.tiles.keys() - self.pending.keys() - self.failed:
            if len(self.pending) >= 4:
                break
            z, x, y = key
            request = QNetworkRequest(QUrl(f"https://tile.openstreetmap.org/{z}/{x}/{y}.png"))
            request.setRawHeader(b"User-Agent", b"SensorLab-PC/1.0 (https://github.com/byhyl/android-sensor-lab-public)")
            request.setAttribute(QNetworkRequest.RedirectPolicyAttribute, QNetworkRequest.ManualRedirectPolicy)
            request.setAttribute(QNetworkRequest.CacheLoadControlAttribute, QNetworkRequest.PreferCache)
            request.setTransferTimeout(5000)
            reply = self.manager.get(request)
            reply.setReadBufferSize(512 * 1024 + 1)
            self.pending[key] = reply
            reply.readyRead.connect(lambda reply=reply: self._bound_reply(reply))
            reply.finished.connect(lambda reply=reply, key=key: self._finished(key, reply))
        if self.pending:
            self.status.emit("正在加载在线底图…")
        elif visible and visible.issubset(self.failed):
            self.status.emit("在线底图暂不可用，轨迹仍可查看。")
        else:
            self.status.emit("")

    @staticmethod
    def _bound_reply(reply):
        if reply.bytesAvailable() > 512 * 1024:
            reply.abort()

    def _finished(self, key, reply):
        if self.pending.get(key) is reply:
            self.pending.pop(key)
            data = reply.readAll()
            image = QImage.fromData(data) if (
                reply.error() == QNetworkReply.NoError
                and reply.attribute(QNetworkRequest.HttpStatusCodeAttribute) == 200
                and data.size() <= 512 * 1024
            ) else QImage()
            if not image.isNull() and image.width() <= 512 and image.height() <= 512:
                self.tiles[key] = image
                if len(self.tiles) > 64:
                    del self.tiles[next(iter(self.tiles))]
            else:
                self.failed.add(key)
            self._load()
            self.update()
        reply.deleteLater()

    def showEvent(self, event):
        super().showEvent(event)
        self._changed()

    def hideEvent(self, event):
        self.timer.stop()
        pending, self.pending = self.pending, {}
        for reply in pending.values():
            reply.abort()
        super().hideEvent(event)

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._changed()

    def mousePressEvent(self, event):
        if event.button() == Qt.LeftButton:
            self.drag = event.position()

    def mouseMoveEvent(self, event):
        if self.drag is None:
            return
        delta = event.position() - self.drag
        scale = 256 * (1 << self.zoom)
        self.center = ((self.center[0] - delta.x() / scale) % 1,
                       min(1, max(0, self.center[1] - delta.y() / scale)))
        self.drag = event.position()
        self._changed()

    def mouseReleaseEvent(self, event):
        self.drag = None

    def wheelEvent(self, event):
        if event.angleDelta().y():
            self.zoom_by(1 if event.angleDelta().y() > 0 else -1)
            event.accept()

    def paintEvent(self, event):
        theme = colors(self)
        painter = QPainter(self)
        painter.setRenderHint(QPainter.Antialiasing)
        painter.fillRect(self.rect(), QColor(theme["map"]))
        for key, area in self._viewport():
            if key in self.tiles:
                painter.drawImage(area, self.tiles[key])
        scale = 256 * (1 << self.zoom)

        def screen(point):
            x, y = point
            return QPointF(self.width() / 2 + self._wrapped(x - self.center[0]) * scale,
                           self.height() / 2 + (y - self.center[1]) * scale)

        for name, series in self.series.items():
            if not series:
                continue
            if name == "gnss":
                painter.setPen(Qt.NoPen)
                painter.setBrush(QColor("#178373"))
                for point in series:
                    painter.drawEllipse(screen(point), 3, 3)
            else:
                path = QPainterPath(screen(series[0]))
                for point in series[1:]:
                    path.lineTo(screen(point))
                painter.setBrush(Qt.NoBrush)
                painter.setPen(QPen(QColor(theme["panel"]), 6, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
                painter.drawPath(path)
                painter.setPen(QPen(QColor(theme["accent"]), 3, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
                painter.drawPath(path)
                painter.setBrush(QColor(theme["accent"]))
                painter.drawEllipse(screen(series[-1]), 4, 4)
