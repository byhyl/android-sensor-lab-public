"""Processing page：运行内置处理插件并查看运行历史。

运行流程：数据集下拉选择项目库数据 -> 插件下拉 -> 参数区 -> TaskRunner 后台运行；
运行在线程池中执行，自动生成 runs/<run_id>/run.json 与 outputs/，完成后可打开目录或查看 run.json。
"""

from __future__ import annotations

import json
from pathlib import Path

from PySide6.QtCore import Qt
from PySide6.QtWidgets import (
    QCheckBox,
    QComboBox,
    QDialog,
    QDoubleSpinBox,
    QFormLayout,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMessageBox,
    QPlainTextEdit,
    QProgressBar,
    QPushButton,
    QSpinBox,
    QTableWidget,
    QTableWidgetItem,
    QVBoxLayout,
    QWidget,
)

from ..config import AppConfig
from ..processing.builtin import builtin_plugins
from ..processing.plugin import PluginRegistry
from ..projects import DatasetRecord, ProjectStore
from ..runtime.task_runner import TaskRunner
from ..workspace.runs import RunRecord, RunStore
from .datasets_page import open_local_path
from .transfer_center import default_project_root


def card() -> QFrame:
    frame = QFrame()
    frame.setObjectName("Card")
    return frame


class RunJsonDialog(QDialog):
    """只读查看 run.json。"""

    def __init__(self, content: str, parent=None):
        super().__init__(parent)
        self.setWindowTitle("run.json")
        self.resize(760, 560)
        layout = QVBoxLayout(self)
        view = QPlainTextEdit()
        view.setReadOnly(True)
        view.setPlainText(content)
        layout.addWidget(view)
        row = QHBoxLayout()
        row.addStretch(1)
        close_btn = QPushButton("关闭")
        close_btn.clicked.connect(self.accept)
        row.addWidget(close_btn)
        layout.addLayout(row)


class ProcessingWidget(QWidget):
    """数据集 + 插件 + 参数 -> TaskRunner 后台运行 -> run.json / 运行历史。"""

    def __init__(self, config: AppConfig | None = None, parent=None):
        super().__init__(parent)
        self.config = config or AppConfig.load()
        self.root = default_project_root(self.config)
        self.store = ProjectStore(self.root)
        self.run_store = RunStore(self.root)
        self.runner = TaskRunner(self.run_store)
        self.registry = PluginRegistry()
        for plugin in builtin_plugins():
            self.registry.register(plugin)
        self._records: list[DatasetRecord] = []
        self._runs: dict[str, RunRecord] = {}
        self._param_widgets: dict[str, QWidget] = {}
        self._param_kinds: dict[str, type] = {}
        self._current_run_id = ""
        self._current_run: RunRecord | None = None
        self._running = False
        self._build()
        self._connect_runner()
        self.refresh_datasets()
        self.refresh_plugins()
        self.refresh_history()

    # -- UI ---------------------------------------------------------------
    def _build(self) -> None:
        layout = QVBoxLayout(self)
        layout.setContentsMargins(4, 4, 4, 4)
        layout.setSpacing(14)

        eyebrow = QLabel("PROCESSING")
        eyebrow.setObjectName("Eyebrow")
        title = QLabel("处理中心")
        title.setObjectName("Title")
        subtitle = QLabel("本地数据集 + 内置插件；运行结果与 run.json 写入项目库 runs/<run_id>/")
        subtitle.setObjectName("Subtitle")
        layout.addWidget(eyebrow)
        layout.addWidget(title)
        layout.addWidget(subtitle)

        run_card = card()
        run_layout = QVBoxLayout(run_card)
        run_layout.setContentsMargins(18, 16, 18, 16)
        run_layout.setSpacing(10)

        pick_row = QHBoxLayout()
        pick_row.addWidget(QLabel("数据集"))
        self.dataset_combo = QComboBox()
        self.dataset_combo.setMinimumWidth(280)
        pick_row.addWidget(self.dataset_combo, 2)
        self.refresh_ds_btn = QPushButton("刷新数据集")
        self.refresh_ds_btn.setObjectName("Ghost")
        self.refresh_ds_btn.clicked.connect(self.refresh_datasets)
        pick_row.addWidget(self.refresh_ds_btn)
        pick_row.addSpacing(12)
        pick_row.addWidget(QLabel("插件"))
        self.plugin_combo = QComboBox()
        self.plugin_combo.setMinimumWidth(240)
        self.plugin_combo.currentIndexChanged.connect(self._on_plugin_changed)
        pick_row.addWidget(self.plugin_combo, 2)
        run_layout.addLayout(pick_row)

        self.params_widget = QWidget()
        self.params_form = QFormLayout(self.params_widget)
        self.params_form.setContentsMargins(0, 4, 0, 4)
        run_layout.addWidget(self.params_widget)

        action_row = QHBoxLayout()
        self.run_btn = QPushButton("开始处理")
        self.run_btn.clicked.connect(self._start_run)
        action_row.addWidget(self.run_btn)
        self.cancel_btn = QPushButton("取消")
        self.cancel_btn.setObjectName("Ghost")
        self.cancel_btn.setEnabled(False)
        self.cancel_btn.clicked.connect(self._cancel_run)
        action_row.addWidget(self.cancel_btn)
        self.progress = QProgressBar()
        self.progress.setRange(0, 100)
        self.progress.setValue(0)
        self.progress.setTextVisible(True)
        self.progress.setMinimumHeight(18)
        action_row.addWidget(self.progress, 1)
        run_layout.addLayout(action_row)

        self.status_label = QLabel("准备就绪")
        self.status_label.setObjectName("Subtitle")
        self.status_label.setWordWrap(True)
        run_layout.addWidget(self.status_label)
        layout.addWidget(run_card)

        detail_card = card()
        detail_layout = QVBoxLayout(detail_card)
        detail_layout.setContentsMargins(18, 16, 18, 16)
        detail_top = QHBoxLayout()
        detail_title = QLabel("当前运行")
        detail_title.setObjectName("Stat")
        detail_top.addWidget(detail_title, 1)
        self.open_run_btn = QPushButton("打开运行目录")
        self.open_run_btn.setObjectName("Ghost")
        self.open_run_btn.setEnabled(False)
        self.open_run_btn.clicked.connect(lambda: self._open_run_dir(self._current_run))
        detail_top.addWidget(self.open_run_btn)
        self.view_json_btn = QPushButton("查看 run.json")
        self.view_json_btn.setObjectName("Ghost")
        self.view_json_btn.setEnabled(False)
        self.view_json_btn.clicked.connect(lambda: self._view_run_json(self._current_run))
        detail_top.addWidget(self.view_json_btn)
        detail_layout.addLayout(detail_top)
        detail_grid = QFormLayout()
        self.detail_id = QLabel("—")
        self.detail_plugin = QLabel("—")
        self.detail_outputs = QLabel("—")
        self.detail_outputs.setWordWrap(True)
        self.detail_dir = QLabel("—")
        self.detail_dir.setWordWrap(True)
        detail_grid.addRow("运行 ID", self.detail_id)
        detail_grid.addRow("状态/插件", self.detail_plugin)
        detail_grid.addRow("输出文件", self.detail_outputs)
        detail_grid.addRow("运行目录", self.detail_dir)
        detail_layout.addLayout(detail_grid)
        layout.addWidget(detail_card)

        history_card = card()
        history_layout = QVBoxLayout(history_card)
        history_layout.setContentsMargins(18, 16, 18, 16)
        history_top = QHBoxLayout()
        history_title = QLabel("运行历史")
        history_title.setObjectName("Stat")
        history_top.addWidget(history_title, 1)
        refresh_history_btn = QPushButton("刷新历史")
        refresh_history_btn.setObjectName("Ghost")
        refresh_history_btn.clicked.connect(self.refresh_history)
        history_top.addWidget(refresh_history_btn)
        self.open_history_btn = QPushButton("打开目录")
        self.open_history_btn.setObjectName("Ghost")
        self.open_history_btn.setEnabled(False)
        self.open_history_btn.clicked.connect(lambda: self._open_run_dir(self._selected_history_run()))
        history_top.addWidget(self.open_history_btn)
        self.json_history_btn = QPushButton("查看 run.json")
        self.json_history_btn.setObjectName("Ghost")
        self.json_history_btn.setEnabled(False)
        self.json_history_btn.clicked.connect(lambda: self._view_run_json(self._selected_history_run()))
        history_top.addWidget(self.json_history_btn)
        history_layout.addLayout(history_top)
        self.history_table = QTableWidget(0, 6)
        self.history_table.setHorizontalHeaderLabels(["运行 ID", "插件", "状态", "耗时", "输入数据集", "创建时间"])
        self.history_table.horizontalHeader().setStretchLastSection(True)
        self.history_table.verticalHeader().setVisible(False)
        self.history_table.setMinimumHeight(150)
        self.history_table.setEditTriggers(QTableWidget.NoEditTriggers)
        self.history_table.setSelectionBehavior(QTableWidget.SelectRows)
        self.history_table.setSelectionMode(QTableWidget.SingleSelection)
        self.history_table.itemSelectionChanged.connect(self._on_history_selection)
        self.history_table.cellDoubleClicked.connect(self._on_history_double_clicked)
        history_layout.addWidget(self.history_table)
        layout.addWidget(history_card)
        layout.addStretch(1)

    def _connect_runner(self) -> None:
        self.runner.started.connect(self._on_started)
        self.runner.progress.connect(self._on_progress)
        self.runner.finished.connect(self._on_finished)
        self.runner.failed.connect(self._on_failed)
        self.runner.cancelled.connect(self._on_cancelled)

    # -- 数据/插件刷新 -----------------------------------------------------
    def refresh(self) -> None:
        """导航切回本页时调用。"""
        if not self._running:
            self.refresh_datasets()
            self.refresh_plugins()
        self.refresh_history()

    def refresh_datasets(self) -> None:
        selected = self.dataset_combo.currentData()
        selected_id = selected.dataset_id if selected is not None else ""
        self._records = self.store.list()
        self.dataset_combo.blockSignals(True)
        self.dataset_combo.clear()
        for record in self._records:
            kind = "标定" if record.kind == "calibration" else ("会话" if record.kind == "session" else record.kind)
            self.dataset_combo.addItem("%s · %s · %s" % (record.dataset_id, kind, record.imported_at), record)
        self.dataset_combo.blockSignals(False)
        if selected_id:
            for index in range(self.dataset_combo.count()):
                data = self.dataset_combo.itemData(index)
                if data is not None and data.dataset_id == selected_id:
                    self.dataset_combo.setCurrentIndex(index)
                    break
        if not self._running:
            self.run_btn.setEnabled(bool(self._records))
        if not self._records:
            self.status_label.setText("项目库暂无数据集：请先在「传输中心」导入 ZIP 或 USB/ADB 数据")
        elif self.status_label.text() == "准备就绪":
            self.status_label.setText("已选择 %d 个数据集，可开始处理" % len(self._records))

    def refresh_plugins(self) -> None:
        current = self.plugin_combo.currentData()
        current_id = current.plugin_id if current is not None else ""
        self.plugin_combo.blockSignals(True)
        self.plugin_combo.clear()
        for plugin in self.registry.list():
            self.plugin_combo.addItem("%s（%s v%s）" % (plugin.name, plugin.plugin_id, plugin.version), plugin)
        self.plugin_combo.blockSignals(False)
        if current_id:
            for index in range(self.plugin_combo.count()):
                data = self.plugin_combo.itemData(index)
                if data is not None and data.plugin_id == current_id:
                    self.plugin_combo.setCurrentIndex(index)
                    break
        self._rebuild_params(self.plugin_combo.currentData())

    def _on_plugin_changed(self, _index: int) -> None:
        self._rebuild_params(self.plugin_combo.currentData())

    def _rebuild_params(self, plugin) -> None:
        while self.params_form.rowCount():
            self.params_form.removeRow(0)
        self._param_widgets = {}
        self._param_kinds = {}
        if plugin is None:
            label = QLabel("请选择插件")
            label.setObjectName("Subtitle")
            self.params_form.addRow("参数", label)
            return
        defaults = plugin.default_params() or {}
        if not defaults:
            label = QLabel("该插件无参数")
            label.setObjectName("Subtitle")
            self.params_form.addRow("参数", label)
            return
        for key, value in defaults.items():
            key = str(key)
            widget: QWidget
            if isinstance(value, bool):
                widget = QCheckBox()
                widget.setChecked(bool(value))
            elif isinstance(value, int):
                spin = QSpinBox()
                spin.setRange(1, 5_000_000)
                spin.setValue(int(value))
                spin.setSingleStep(1000)
                widget = spin
            elif isinstance(value, float):
                double = QDoubleSpinBox()
                double.setRange(0.0, 1e9)
                double.setDecimals(4)
                double.setValue(float(value))
                widget = double
            else:
                widget = QLineEdit(str(value))
            self._param_widgets[key] = widget
            self._param_kinds[key] = type(value)
            self.params_form.addRow(key, widget)

    def _collect_params(self) -> dict:
        params: dict = {}
        for key, widget in self._param_widgets.items():
            if isinstance(widget, QCheckBox):
                params[key] = bool(widget.isChecked())
            elif isinstance(widget, QSpinBox):
                params[key] = int(widget.value())
            elif isinstance(widget, QDoubleSpinBox):
                params[key] = float(widget.value())
            elif isinstance(widget, QLineEdit):
                text = widget.text().strip()
                kind = self._param_kinds.get(key)
                if kind is int:
                    try:
                        params[key] = int(text)
                    except ValueError:
                        params[key] = text
                elif kind is float:
                    try:
                        params[key] = float(text)
                    except ValueError:
                        params[key] = text
                else:
                    params[key] = text
        return params

    # -- 运行/取消 ---------------------------------------------------------
    def _start_run(self) -> None:
        if self._running:
            return
        record = self.dataset_combo.currentData()
        plugin = self.plugin_combo.currentData()
        if record is None:
            self.status_label.setText("请先选择数据集（项目库为空时请先在传输中心导入）")
            return
        if plugin is None:
            self.status_label.setText("请选择处理插件")
            return
        if not Path(record.path).is_dir():
            self.status_label.setText("数据集目录不存在：" + record.path)
            return
        params = self._collect_params()
        try:
            errors = plugin.validate(record, params)
        except Exception as exc:
            errors = ["插件参数校验异常：" + str(exc)]
        if errors:
            self.status_label.setText("参数校验失败：" + "；".join(errors))
            QMessageBox.warning(self, "参数校验失败", "\n".join(errors))
            return
        try:
            run_id = self.runner.submit_plugin(plugin, record, params)
        except Exception as exc:
            self.status_label.setText("启动失败：" + str(exc))
            QMessageBox.warning(self, "启动失败", str(exc))
            return
        self._current_run_id = run_id
        self._current_run = None
        self._set_running(True)
        self.progress.setValue(0)
        self.status_label.setText("已提交运行：" + run_id)

    def _cancel_run(self) -> None:
        if not self._current_run_id:
            return
        if self.runner.cancel(self._current_run_id):
            self.status_label.setText("正在取消：" + self._current_run_id)
            self.cancel_btn.setEnabled(False)
        else:
            self.status_label.setText("运行已结束，无需取消")

    def _set_running(self, running: bool) -> None:
        self._running = running
        self.run_btn.setEnabled((not running) and bool(self._records))
        self.cancel_btn.setEnabled(running)
        self.dataset_combo.setEnabled(not running)
        self.plugin_combo.setEnabled(not running)
        self.refresh_ds_btn.setEnabled(not running)

    # -- Runner 信号 -------------------------------------------------------
    def _on_started(self, run_id: str) -> None:
        if run_id != self._current_run_id:
            return
        self.progress.setValue(0)
        self.status_label.setText("运行中：" + run_id)

    def _on_progress(self, run_id: str, percent: float, message: str) -> None:
        if run_id != self._current_run_id:
            return
        self.progress.setValue(int(max(0.0, min(100.0, percent))))
        self.status_label.setText("%d%% %s" % (int(percent), message))

    def _on_finished(self, run_id: str, result) -> None:
        if run_id != self._current_run_id:
            return
        self.progress.setValue(100)
        self._set_running(False)
        record = self._load_run(run_id)
        self._show_run(record)
        message = getattr(result, "message", "") or ""
        self.status_label.setText("运行完成：" + run_id + ((" · " + message) if message else ""))
        self.refresh_history()

    def _on_failed(self, run_id: str, message: str) -> None:
        if run_id != self._current_run_id:
            return
        self._set_running(False)
        record = self._load_run(run_id)
        self._show_run(record)
        self.status_label.setText("运行失败：" + message)
        QMessageBox.warning(self, "处理失败", message)
        self.refresh_history()

    def _on_cancelled(self, run_id: str) -> None:
        if run_id != self._current_run_id:
            return
        self._set_running(False)
        record = self._load_run(run_id)
        self._show_run(record)
        self.status_label.setText("运行已取消：" + run_id)
        self.refresh_history()

    # -- 详情/历史 ---------------------------------------------------------
    def _load_run(self, run_id: str) -> RunRecord | None:
        try:
            return self.run_store.load(run_id)
        except (FileNotFoundError, ValueError):
            return None

    def _show_run(self, record: RunRecord | None) -> None:
        self._current_run = record
        if record is None:
            self.detail_id.setText("—")
            self.detail_plugin.setText("—")
            self.detail_outputs.setText("—")
            self.detail_dir.setText("—")
            self.open_run_btn.setEnabled(False)
            self.view_json_btn.setEnabled(False)
            return
        self.detail_id.setText(record.run_id)
        self.detail_plugin.setText("%s · %s" % (record.status, record.plugin_id))
        outputs = [str(item.get("path", "")) for item in record.outputs if item.get("path")]
        self.detail_outputs.setText("\n".join(outputs) if outputs else "（无输出文件）")
        self.detail_dir.setText(record.path or "—")
        self.open_run_btn.setEnabled(bool(record.path))
        self.view_json_btn.setEnabled(bool(record.path))

    def refresh_history(self) -> None:
        records = self.run_store.list()
        self._runs = {record.run_id: record for record in records}
        self.history_table.blockSignals(True)
        self.history_table.setRowCount(0)
        for record in records:
            row = self.history_table.rowCount()
            self.history_table.insertRow(row)
            values = [
                record.run_id,
                record.plugin_id,
                record.status,
                "%.2fs" % record.duration_s,
                record.dataset_id or "—",
                record.created_at,
            ]
            for column, text in enumerate(values):
                item = QTableWidgetItem(text)
                if column == 0:
                    item.setData(Qt.UserRole, record.run_id)
                self.history_table.setItem(row, column, item)
        self.history_table.blockSignals(False)
        self._on_history_selection()

    def _on_history_selection(self) -> None:
        has_selection = self.history_table.currentRow() >= 0
        self.open_history_btn.setEnabled(has_selection)
        self.json_history_btn.setEnabled(has_selection)
        record = self._selected_history_run()
        if record is not None:
            self._show_run(record)

    def _selected_history_run(self) -> RunRecord | None:
        row = self.history_table.currentRow()
        if row < 0:
            return None
        item = self.history_table.item(row, 0)
        run_id = item.data(Qt.UserRole) if item is not None else None
        return self._runs.get(run_id) if run_id else None

    def _on_history_double_clicked(self, row: int, _column: int) -> None:
        item = self.history_table.item(row, 0)
        run_id = item.data(Qt.UserRole) if item is not None else None
        record = self._runs.get(run_id) if run_id else None
        if record is not None:
            self._show_run(record)

    # -- 打开目录/查看 run.json -------------------------------------------
    def _open_run_dir(self, record: RunRecord | None) -> None:
        if record is None or not record.path:
            return
        open_local_path(record.path)

    def _view_run_json(self, record: RunRecord | None) -> None:
        if record is None or not record.path:
            return
        path = Path(record.path) / "run.json"
        try:
            content = path.read_text(encoding="utf-8")
        except OSError as exc:
            QMessageBox.warning(self, "无法读取 run.json", str(exc))
            return
        RunJsonDialog(content, self).exec()

    # -- 关闭 --------------------------------------------------------------
    def shutdown(self) -> None:
        """窗口关闭：请求取消所有运行并抑制后续信号。"""
        self.runner.shutdown()
