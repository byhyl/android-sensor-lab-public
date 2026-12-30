"""Datasets page: list imported project datasets and inspect manifest/receipt."""

from __future__ import annotations

import json
import math
from pathlib import Path

from PySide6.QtCore import Qt, QUrl, Signal
from PySide6.QtGui import QDesktopServices
from PySide6.QtWidgets import (
    QComboBox,
    QFileDialog,
    QFrame,
    QGridLayout,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QLineEdit,
    QPlainTextEdit,
    QPushButton,
    QSplitter,
    QStackedWidget,
    QTabWidget,
    QTableWidget,
    QTableWidgetItem,
    QVBoxLayout,
    QWidget,
)

from ..config import AppConfig
from ..projects import DatasetRecord, ProjectStore
from .transfer_center import default_project_root
from .osm_trajectory import OsmTrajectory
from .trajectory_preview import FRAMES, TrajectoryView, read_trajectory


def card() -> QFrame:
    frame = QFrame()
    frame.setObjectName("Card")
    return frame


def open_local_path(path: str | Path) -> None:
    QDesktopServices.openUrl(QUrl.fromLocalFile(str(path)))


def read_receipt(record: DatasetRecord) -> dict:
    path = Path(record.path) / "import_receipt.json"
    if not path.exists():
        return {}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def load_manifest(record: DatasetRecord) -> tuple[Path | None, dict]:
    root = Path(record.path)
    if not root.is_dir():
        return None, {}
    for name in ("session_manifest.json", "capture_manifest.json"):
        for path in sorted(root.rglob(name)):
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            if isinstance(data, dict):
                return path, data
    return None, {}


def format_bytes(size: int) -> str:
    if size >= 1024 * 1024 * 1024:
        return "%.2f GB" % (size / (1024.0 ** 3))
    if size >= 1024 * 1024:
        return "%.2f MB" % (size / (1024.0 ** 2))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % int(size)


class DatasetsWidget(QWidget):
    """数据集浏览：列表 + manifest 摘要/文件清单/根目录。"""

    process_requested = Signal(str)
    import_requested = Signal()

    def __init__(self, config: AppConfig | None = None, parent=None):
        super().__init__(parent)
        self.config = config or AppConfig.load()
        self.root = default_project_root(self.config)
        self.store = ProjectStore(self.root)
        self._records: list[DatasetRecord] = []
        self._current: DatasetRecord | None = None
        self._trajectory = {}
        self._build()
        self.refresh()

    def _build(self) -> None:
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(13)
        header = QHBoxLayout()
        title = QLabel("数据集与轨迹")
        title.setObjectName("Title")
        header.addWidget(title, 1)
        open_track = QPushButton("打开轨迹 CSV")
        open_track.setObjectName("Ghost")
        open_track.clicked.connect(self._choose_trajectory)
        header.addWidget(open_track)
        import_button = QPushButton("导入数据")
        import_button.clicked.connect(self.import_requested)
        header.addWidget(import_button)
        layout.addLayout(header)

        split = QSplitter(Qt.Horizontal)
        split.setChildrenCollapsible(False)
        layout.addWidget(split, 1)
        list_card = card()
        list_card.setMinimumWidth(235)
        list_layout = QVBoxLayout(list_card)
        list_layout.setContentsMargins(13, 13, 13, 13)
        top = QHBoxLayout()
        self.count_label = QLabel()
        self.count_label.setObjectName("Subtitle")
        top.addWidget(self.count_label, 1)
        refresh = QPushButton("刷新")
        refresh.setObjectName("Ghost")
        refresh.clicked.connect(self.refresh)
        top.addWidget(refresh)
        list_layout.addLayout(top)
        self.search = QLineEdit()
        self.search.setPlaceholderText("搜索数据集")
        self.search.setAccessibleName("搜索数据集")
        self.search.textChanged.connect(self._render_rows)
        list_layout.addWidget(self.search)

        self.table = QTableWidget(0, 3)
        self.table.setHorizontalHeaderLabels(["数据集", "类型", "文件"])
        self.table.horizontalHeader().setSectionResizeMode(0, QHeaderView.Stretch)
        self.table.horizontalHeader().setSectionResizeMode(1, QHeaderView.ResizeToContents)
        self.table.horizontalHeader().setSectionResizeMode(2, QHeaderView.ResizeToContents)
        self.table.verticalHeader().hide()
        self.table.setAlternatingRowColors(True)
        self.table.setShowGrid(False)
        self.table.setEditTriggers(QTableWidget.NoEditTriggers)
        self.table.setSelectionBehavior(QTableWidget.SelectRows)
        self.table.setSelectionMode(QTableWidget.SingleSelection)
        self.table.itemSelectionChanged.connect(self._on_selection)
        list_layout.addWidget(self.table, 1)
        root_button = QPushButton("打开项目目录")
        root_button.setObjectName("Ghost")
        root_button.clicked.connect(lambda: open_local_path(self.root))
        list_layout.addWidget(root_button, alignment=Qt.AlignLeft)
        split.addWidget(list_card)

        detail = card()
        body = QVBoxLayout(detail)
        body.setContentsMargins(15, 13, 15, 13)
        title_row = QHBoxLayout()
        self.detail_title = QLabel("数据集详情")
        self.detail_title.setTextFormat(Qt.PlainText)
        self.detail_title.setWordWrap(True)
        self.detail_title.setObjectName("SectionTitle")
        title_row.addWidget(self.detail_title, 1)
        self.open_dataset_btn = QPushButton("打开目录")
        self.open_dataset_btn.setObjectName("Ghost")
        self.open_dataset_btn.clicked.connect(self._open_dataset_dir)
        title_row.addWidget(self.open_dataset_btn)
        self.process_button = QPushButton("处理此数据集")
        self.process_button.clicked.connect(lambda: self.process_requested.emit(self._current.dataset_id) if self._current else None)
        title_row.addWidget(self.process_button)
        body.addLayout(title_row)

        self.tabs = QTabWidget()
        track_page = QWidget()
        track_layout = QVBoxLayout(track_page)
        track_layout.setContentsMargins(12, 12, 12, 10)
        track_top = QHBoxLayout()
        self.track_frame = QComboBox()
        self.track_frame.setAccessibleName("轨迹坐标系")
        self.track_frame.currentIndexChanged.connect(self._render_track)
        track_top.addWidget(self.track_frame)
        self.track_legend = QLabel("● 推算轨迹     • GNSS 参考点")
        self.track_legend.setObjectName("Subtitle")
        track_top.addWidget(self.track_legend)
        track_top.addStretch()
        self.map_toggle = QPushButton("在线地图")
        self.map_toggle.setObjectName("Ghost")
        self.map_toggle.setCheckable(True)
        self.map_toggle.toggled.connect(self._toggle_map)
        track_top.addWidget(self.map_toggle)
        track_layout.addLayout(track_top)
        self.track_stack = QStackedWidget()
        self.track_view = TrajectoryView()
        self.osm = OsmTrajectory()
        self.track_stack.addWidget(self.track_view)
        self.track_stack.addWidget(self.osm)
        track_layout.addWidget(self.track_stack, 1)
        self.osm_tools = QWidget()
        tools = QHBoxLayout(self.osm_tools)
        tools.setContentsMargins(0, 0, 0, 0)
        attribution = QLabel('<a href="https://www.openstreetmap.org/copyright">© OpenStreetMap contributors</a>')
        attribution.setOpenExternalLinks(True)
        tools.addWidget(attribution)
        self.osm_status = QLabel()
        self.osm_status.setObjectName("Subtitle")
        self.osm.status.connect(self.osm_status.setText)
        tools.addWidget(self.osm_status, 1)
        fit = QPushButton("定位到轨迹")
        fit.setObjectName("Ghost")
        fit.clicked.connect(self.osm.recenter)
        tools.addWidget(fit)
        track_layout.addWidget(self.osm_tools)
        self.osm_tools.hide()
        self.track_caption = QLabel()
        self.track_caption.setTextFormat(Qt.PlainText)
        self.track_caption.setWordWrap(True)
        self.track_caption.setObjectName("Subtitle")
        track_layout.addWidget(self.track_caption)
        self.tabs.addTab(track_page, "轨迹")

        info_page = QWidget()
        info_layout = QVBoxLayout(info_page)
        info_layout.setContentsMargins(12, 12, 12, 10)
        grid = QGridLayout()
        self.manifest_label = QLabel()
        self.kind_label = QLabel()
        self.source_label = QLabel()
        self.imported_label = QLabel()
        self.root_label = QLabel()
        self.root_label.setWordWrap(True)
        self.root_label.setTextInteractionFlags(Qt.TextSelectableByMouse)
        for row, (caption, widget) in enumerate((
            ("清单格式", self.manifest_label), ("类型", self.kind_label),
            ("来源", self.source_label), ("导入时间", self.imported_label), ("保存目录", self.root_label),
        )):
            label = QLabel(caption)
            label.setObjectName("Subtitle")
            widget.setTextFormat(Qt.PlainText)
            grid.addWidget(label, row, 0)
            grid.addWidget(widget, row, 1)
        grid.setColumnStretch(1, 1)
        info_layout.addLayout(grid)
        self.manifest_view = QPlainTextEdit()
        self.manifest_view.setReadOnly(True)
        self.manifest_view.setPlaceholderText("未找到采集清单")
        info_layout.addWidget(self.manifest_view, 1)
        self.tabs.addTab(info_page, "采集信息")

        self.files_table = QTableWidget(0, 3)
        self.files_table.setHorizontalHeaderLabels(["相对路径", "大小", "SHA-256"])
        self.files_table.horizontalHeader().setSectionResizeMode(0, QHeaderView.Stretch)
        self.files_table.horizontalHeader().setSectionResizeMode(1, QHeaderView.ResizeToContents)
        self.files_table.horizontalHeader().setSectionResizeMode(2, QHeaderView.ResizeToContents)
        self.files_table.verticalHeader().hide()
        self.files_table.setEditTriggers(QTableWidget.NoEditTriggers)
        self.tabs.addTab(self.files_table, "文件")
        body.addWidget(self.tabs, 1)
        split.addWidget(detail)
        split.setStretchFactor(1, 1)
        split.setSizes([305, 650])

    # -- 刷新/选择 --------------------------------------------------------
    def refresh(self) -> None:
        self._records = self.store.list()
        self._render_rows()

    def _render_rows(self, _text="") -> None:
        previous = self._current.dataset_id if self._current else None
        query = self.search.text().strip().casefold()
        records = [record for record in self._records if query in record.dataset_id.casefold()]
        self.count_label.setText(f"{len(records)} 个数据集")
        self.table.blockSignals(True)
        self.table.setRowCount(len(records))
        row_to_select = 0
        for row, record in enumerate(records):
            kind = {"session": "会话", "calibration": "标定"}.get(record.kind, record.kind)
            for column, text in enumerate((record.dataset_id, kind, str(record.file_count))):
                item = QTableWidgetItem(text)
                if column == 0:
                    item.setData(Qt.UserRole, record.dataset_id)
                    item.setToolTip(record.dataset_id)
                self.table.setItem(row, column, item)
            if record.dataset_id == previous:
                row_to_select = row
        if records:
            self.table.selectRow(row_to_select)
        self.table.blockSignals(False)
        self._show_details(self._selected_record() if records else None)

    def _selected_record(self) -> DatasetRecord | None:
        row = self.table.currentRow()
        if row < 0:
            return None
        item = self.table.item(row, 0)
        dataset_id = item.data(Qt.UserRole) if item is not None else None
        for record in self._records:
            if record.dataset_id == dataset_id:
                return record
        return None

    def _on_selection(self) -> None:
        self._show_details(self._selected_record())

    def _show_details(self, record: DatasetRecord | None) -> None:
        self._current = record
        self.process_button.setEnabled(record is not None)
        self._clear_track()
        if record is None:
            self.detail_title.setText("数据集详情")
            for label in (self.manifest_label, self.kind_label, self.source_label, self.imported_label, self.root_label):
                label.setText("—")
            self.manifest_view.setPlainText("")
            self.files_table.setRowCount(0)
            self.open_dataset_btn.setEnabled(False)
            return
        self.detail_title.setText(record.dataset_id)
        self.manifest_label.setText(record.manifest_schema or "—")
        self.kind_label.setText(record.kind or "—")
        self.source_label.setText(record.source or "—")
        self.imported_label.setText(record.imported_at or "—")
        self.root_label.setText(record.path)
        self.open_dataset_btn.setEnabled(True)

        manifest_path, manifest = load_manifest(record)
        if manifest:
            text = json.dumps(manifest, ensure_ascii=False, indent=2)
            if len(text) > 5000:
                text = text[:5000] + "\n...（已截断）"
            self.manifest_view.setPlainText("# " + str(manifest_path) + "\n" + text)
        else:
            self.manifest_view.setPlainText("")

        receipt = read_receipt(record)
        files = receipt.get("files") or []
        root = Path(record.path).resolve()
        for entry in files:
            if not isinstance(entry, dict):
                continue
            candidate = (root / str(entry.get("path", ""))).resolve()
            if (candidate.name.casefold().startswith("sensorlab-trajectory")
                    and candidate.suffix.casefold() == ".csv" and candidate.is_relative_to(root) and candidate.is_file()):
                self._load_track(candidate)
                break
        self.files_table.setRowCount(0)
        for entry in files:
            if not isinstance(entry, dict):
                continue
            row = self.files_table.rowCount()
            self.files_table.insertRow(row)
            self.files_table.setItem(row, 0, QTableWidgetItem(str(entry.get("path", ""))))
            self.files_table.setItem(row, 1, QTableWidgetItem(format_bytes(entry["size"] if type(entry.get("size")) is int else 0)))
            self.files_table.setItem(row, 2, QTableWidgetItem(str(entry.get("sha256", ""))[:16]))
        if not files:
            self.files_table.setRowCount(0)

    def _clear_track(self) -> None:
        self._trajectory = {}
        self.track_frame.clear()
        self.map_toggle.setEnabled(False)
        self.track_stack.setCurrentWidget(self.track_view)
        self.osm_tools.hide()
        self.track_frame.hide()
        self.track_legend.hide()
        self.track_view.set_series({})
        self.track_caption.setText("支持 Android 导出的 SensorLab 轨迹 CSV。")

    def _choose_trajectory(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "打开轨迹 CSV", str(self.root), "轨迹 CSV (*.csv)")
        if path:
            self._load_track(Path(path))
            self.tabs.setCurrentIndex(0)

    def _load_track(self, path: Path) -> None:
        self._clear_track()
        try:
            self._trajectory = read_trajectory(path)
        except (OSError, UnicodeError, ValueError) as error:
            self.track_caption.setText(f"无法打开轨迹：{error}")
            return
        self._track_name = path.name
        for frame, lat, lon in sorted(self._trajectory):
            name = FRAMES[frame]
            if lat and lon and len(self._trajectory) > 1 and sum(key[0] == frame for key in self._trajectory) > 1:
                name += f" · {lat}, {lon}"
            self.track_frame.addItem(name, (frame, lat, lon))
        self.track_frame.show()
        self._render_track()

    def _render_track(self, _index=0) -> None:
        key = self.track_frame.currentData()
        series = self._trajectory.get(key, {})
        self.track_view.set_series(series)
        self.track_legend.setVisible("gnss" in series)
        origin = self._map_origin()
        self.map_toggle.setEnabled(origin is not None)
        if origin is None:
            self.track_stack.setCurrentWidget(self.track_view)
            self.osm_tools.hide()
        elif self.map_toggle.isChecked():
            self.osm.set_track(*origin, series)
            self.track_stack.setCurrentWidget(self.osm)
            self.osm_tools.show()
        if series:
            count = sum(map(len, series.values()))
            self.track_caption.setText(f"{self._track_name}  ·  {count} 个点")

    def _map_origin(self):
        key = self.track_frame.currentData()
        if not key or key[0] != "enu":
            return None
        try:
            lat, lon = float(key[1]), float(key[2])
        except (TypeError, ValueError):
            return None
        if not (math.isfinite(lat) and math.isfinite(lon) and -85.051129 <= lat <= 85.051129 and -180 <= lon <= 180):
            return None
        return lat, lon

    def _toggle_map(self, enabled):
        if not enabled:
            self.track_stack.setCurrentWidget(self.track_view)
            self.osm_tools.hide()
        else:
            self._render_track()

    def _open_dataset_dir(self) -> None:
        if self._current is not None:
            open_local_path(self._current.path)
