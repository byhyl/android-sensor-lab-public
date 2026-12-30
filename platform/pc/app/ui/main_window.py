"""Main window: sidebar + personal center + transfer center + datasets + processing."""

from __future__ import annotations

from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (
    QApplication,
    QComboBox,
    QHBoxLayout,
    QLabel,
    QListWidget,
    QListWidgetItem,
    QMainWindow,
    QPushButton,
    QStackedWidget,
    QVBoxLayout,
    QWidget,
)

from ..api import ApiError
from ..build_info import VERSION
from ..session import Session
from .datasets_page import DatasetsWidget
from .overview_page import OverviewWidget
from .theme import apply_theme
from .personal_center import PersonalCenterWidget
from .processing_page import ProcessingWidget
from .transfer_center import TransferCenterWidget
from .update_dialog import open_update_dialog, updates_available


class MainWindow(QMainWindow):
    logoutRequested = Signal()

    def __init__(self, session: Session, load_remote: bool = True, parent=None):
        super().__init__(parent)
        self.session = session
        self.setWindowTitle("SensorLab 工作台")
        self.resize(1180, 760)
        self.setMinimumSize(880, 650)

        central = QWidget()
        central.setObjectName("Canvas")
        layout = QHBoxLayout(central)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)
        sidebar = QWidget()
        sidebar.setObjectName("Sidebar")
        sidebar.setFixedWidth(202)
        side_layout = QVBoxLayout(sidebar)
        side_layout.setContentsMargins(14, 18, 14, 14)
        side_layout.setSpacing(13)
        identity = QHBoxLayout()
        mark = QLabel("SL")
        mark.setObjectName("BrandMark")
        mark.setAlignment(Qt.AlignCenter)
        mark.setFixedSize(34, 34)
        brand = QLabel("SensorLab")
        brand.setObjectName("Brand")
        identity.addWidget(mark)
        identity.addWidget(brand, 1)
        side_layout.addLayout(identity)
        self.nav = QListWidget()
        self.nav.setAccessibleName("工作台导航")
        for label in ("概览", "传输中心", "数据集与轨迹", "处理中心", "账号与设置"):
            self.nav.addItem(QListWidgetItem(label))
        side_layout.addWidget(self.nav, 1)
        self.user_badge = QLabel()
        self.user_badge.setObjectName("Subtitle")
        self.user_badge.setTextFormat(Qt.PlainText)
        self.user_badge.setWordWrap(True)
        side_layout.addWidget(self.user_badge)
        self.theme_picker = QComboBox()
        self.theme_picker.setAccessibleName("外观主题")
        self.theme_picker.addItem("浅色主题", "light")
        self.theme_picker.addItem("深色主题", "dark")
        self.theme_picker.setCurrentIndex(1 if session.config.theme == "dark" else 0)
        self.theme_picker.currentIndexChanged.connect(self._change_theme)
        side_layout.addWidget(self.theme_picker)
        layout.addWidget(sidebar)

        self.stack = QStackedWidget()
        content = QVBoxLayout()
        content.setContentsMargins(20, 17, 20, 14)
        content.addWidget(self.stack)
        layout.addLayout(content, 1)

        self.personal = PersonalCenterWidget(session)
        self.transfer = TransferCenterWidget(session.config)
        self.datasets = DatasetsWidget(session.config)
        self.processing = ProcessingWidget(session.config)
        self.overview = OverviewWidget(self.datasets.root)
        self.overview.open_import.connect(lambda: self.nav.setCurrentRow(1))
        self.overview.open_datasets.connect(lambda: self.nav.setCurrentRow(2))
        self.overview.open_processing.connect(lambda: self.nav.setCurrentRow(3))
        self.overview.select_dataset.connect(self._open_dataset)
        self.datasets.import_requested.connect(lambda: self.nav.setCurrentRow(1))
        self.datasets.process_requested.connect(self._process_dataset)

        settings = QWidget()
        settings_layout = QVBoxLayout(settings)
        settings_layout.setContentsMargins(0, 0, 0, 0)
        settings_layout.addWidget(self.personal, 1)
        footer = QHBoxLayout()
        footer.addWidget(QLabel(f"SensorLab PC {VERSION}"), 1)
        if updates_available():
            update_button = QPushButton("检查更新")
            update_button.setObjectName("Ghost")
            update_button.clicked.connect(lambda: open_update_dialog(self))
            footer.addWidget(update_button)
        settings_layout.addLayout(footer)
        for page in (self.overview, self.transfer, self.datasets, self.processing, settings):
            self.stack.addWidget(page)
        self.setCentralWidget(central)

        self.nav.currentRowChanged.connect(self._on_nav_changed)
        self.nav.setCurrentRow(0)
        self.personal.logoutRequested.connect(self.logoutRequested.emit)
        self._refresh_header()
        if load_remote:
            try:
                data = session.me()
                self.personal.refresh(load_remote=False, data=data)
            except ApiError as exc:
                self.statusBar().showMessage("资料刷新失败：" + exc.message)

    def _on_nav_changed(self, index: int) -> None:
        self.stack.setCurrentIndex(index)
        widget = self.stack.widget(index)
        if widget is self.overview:
            self.overview.refresh()
        elif widget is self.datasets:
            self.datasets.refresh()
        elif widget is self.processing:
            self.processing.refresh()
        elif widget is self.transfer:
            self.transfer.refresh_imported()

    def _change_theme(self, _index):
        mode = self.theme_picker.currentData()
        self.session.config.theme = mode
        apply_theme(QApplication.instance(), mode)
        try:
            self.session.config.save()
        except OSError:
            self.statusBar().showMessage("无法保存主题设置")

    def _open_dataset(self, dataset_id):
        self.nav.setCurrentRow(2)
        self.datasets.search.clear()
        for row in range(self.datasets.table.rowCount()):
            if self.datasets.table.item(row, 0).data(Qt.UserRole) == dataset_id:
                self.datasets.table.selectRow(row)
                break

    def _process_dataset(self, dataset_id):
        self.nav.setCurrentRow(3)
        for index in range(self.processing.dataset_combo.count()):
            record = self.processing.dataset_combo.itemData(index)
            if record and record.dataset_id == dataset_id:
                self.processing.dataset_combo.setCurrentIndex(index)
                break

    def closeEvent(self, event) -> None:
        try:
            self.processing.shutdown()
        finally:
            super().closeEvent(event)

    def _refresh_header(self) -> None:
        user = self.session.user or {}
        email = user.get("email") or "--"
        self.user_badge.setText("登录账号\n" + str(email))
