"""Start page and live snapshot of the local project library."""

from __future__ import annotations

from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import QHBoxLayout, QLabel, QListWidget, QListWidgetItem, QPushButton, QVBoxLayout, QWidget

from ..projects import ProjectStore
from ..workspace.runs import RunStore
from .datasets_page import card
from .trajectory_preview import TrajectoryView


class OverviewWidget(QWidget):
    open_import = Signal()
    open_datasets = Signal()
    open_processing = Signal()
    select_dataset = Signal(str)

    def __init__(self, root, parent=None):
        super().__init__(parent)
        self.store = ProjectStore(root)
        self.runs = RunStore(root)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(14)

        header = QLabel("概览")
        header.setObjectName("Title")
        layout.addWidget(header)
        hero = card()
        hero.setObjectName("Hero")
        hero_row = QHBoxLayout(hero)
        hero_row.setContentsMargins(20, 14, 15, 14)
        hero_row.setSpacing(20)
        lead = QVBoxLayout()
        lead.setSpacing(9)
        title = QLabel("传感器后处理")
        title.setObjectName("SectionTitle")
        lead.addWidget(title)
        summary = QLabel("导入手机采集数据，查看轨迹并运行质量分析。")
        summary.setObjectName("Subtitle")
        summary.setWordWrap(True)
        lead.addWidget(summary)
        buttons = QHBoxLayout()
        import_button = QPushButton("导入数据")
        import_button.clicked.connect(self.open_import)
        buttons.addWidget(import_button)
        dataset_button = QPushButton("查看数据集")
        dataset_button.setObjectName("Ghost")
        dataset_button.clicked.connect(self.open_datasets)
        buttons.addWidget(dataset_button)
        buttons.addStretch()
        lead.addLayout(buttons)
        hero_row.addLayout(lead, 4)
        visual = TrajectoryView(illustration=True)
        visual.setMinimumHeight(126)
        visual.setMaximumHeight(150)
        hero_row.addWidget(visual, 3)
        layout.addWidget(hero)

        metrics = QHBoxLayout()
        metrics.setSpacing(12)
        self.metrics = []
        for name in ("数据集", "运行中", "已完成"):
            tile = card()
            box = QVBoxLayout(tile)
            box.setContentsMargins(14, 9, 14, 10)
            label = QLabel(name)
            label.setObjectName("Subtitle")
            value = QLabel("0")
            value.setObjectName("Stat")
            box.addWidget(label)
            box.addWidget(value)
            metrics.addWidget(tile, 1)
            self.metrics.append(value)
        layout.addLayout(metrics)

        recent = QHBoxLayout()
        recent.setSpacing(12)
        self.recent_datasets = self._activity_panel(recent, "最近导入", "全部数据集", self.open_datasets)
        self.recent_runs = self._activity_panel(recent, "最近任务", "处理中心", self.open_processing)
        self.recent_datasets.itemActivated.connect(self._activate_dataset)
        layout.addLayout(recent, 1)
        self.refresh()

    def _activity_panel(self, layout, title, action, signal):
        panel = card()
        body = QVBoxLayout(panel)
        body.setContentsMargins(13, 9, 13, 10)
        header = QHBoxLayout()
        label = QLabel(title)
        label.setObjectName("SectionTitle")
        button = QPushButton(action)
        button.setObjectName("Ghost")
        button.clicked.connect(signal)
        header.addWidget(label, 1)
        header.addWidget(button)
        body.addLayout(header)
        rows = QListWidget()
        body.addWidget(rows, 1)
        layout.addWidget(panel, 1)
        return rows

    def _activate_dataset(self, item):
        dataset_id = item.data(Qt.UserRole)
        if dataset_id:
            self.select_dataset.emit(dataset_id)

    def refresh(self):
        datasets = self.store.list()
        runs = self.runs.list()
        for label, count in zip(self.metrics, (len(datasets), sum(r.status == "running" for r in runs), sum(r.ok for r in runs))):
            label.setText(str(count))
        self.recent_datasets.clear()
        for record in datasets[:5]:
            item = QListWidgetItem(f"{record.dataset_id}   ·   {record.file_count} 个文件")
            item.setData(Qt.UserRole, record.dataset_id)
            item.setToolTip(record.dataset_id)
            self.recent_datasets.addItem(item)
        if not datasets:
            self.recent_datasets.addItem("还没有导入的数据集")
        self.recent_runs.clear()
        labels = {"running": "运行中", "succeeded": "已完成", "failed": "失败", "cancelled": "已取消"}
        for run in runs[:5]:
            self.recent_runs.addItem(f"{run.dataset_id}   ·   {labels.get(run.status, run.status)}")
        if not runs:
            self.recent_runs.addItem("还没有处理任务")
