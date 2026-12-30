"""Transfer center: A (USB/ADB), B (LAN), C (ZIP), D (cloud storage) dataset transfer."""

from __future__ import annotations

import os
from pathlib import Path

from PySide6.QtCore import Qt, QThread, Signal
from PySide6.QtWidgets import (
    QComboBox,
    QFileDialog,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QMessageBox,
    QProgressBar,
    QPushButton,
    QScrollArea,
    QSpinBox,
    QTableWidget,
    QTableWidgetItem,
    QVBoxLayout,
    QWidget,
)

from ..config import AppConfig, config_dir
from ..io.cloud_sync import CloudSync
from ..io.lan_source import LanClient, LanDataset, LanError, LanSource
from ..io.storage import LocalFolderProvider, StorageError, StorageItem, StorageNotFoundError, WebDavProvider
from ..projects import ProjectStore, DatasetRecord
from ..transfer import AdbClient, RemoteDataset, TransferError, import_remote, import_zip

LAN_DEFAULT_PORT = 8787
LAN_CONNECT_TIMEOUT = 10.0
STORAGE_CONNECT_TIMEOUT = 15.0


def _card() -> QFrame:
    frame = QFrame()
    frame.setObjectName("Card")
    return frame


def default_project_root(config: AppConfig) -> Path:
    override = os.environ.get("SENSORLAB_PROJECTS")
    if override:
        return Path(override)
    if config.project_root:
        return Path(config.project_root)
    return config_dir() / "projects"


class RefreshWorker(QThread):
    finished_ok = Signal(list, str)
    failed = Signal(str)

    def __init__(self, adb: AdbClient, parent=None):
        super().__init__(parent)
        self.adb = adb

    def run(self) -> None:
        try:
            devices = [d for d in self.adb.devices() if d.get("state") == "device"]
            if not devices:
                self.finished_ok.emit([], "未检测到已授权的 USB 设备（adb devices 为空或 unauthorized）")
                return
            serial = devices[0]["serial"]
            datasets = self.adb.list_remote(serial)
            self.finished_ok.emit(datasets, "设备：" + serial + "，发现 " + str(len(datasets)) + " 个数据集")
        except TransferError as exc:
            self.failed.emit(str(exc))
        except Exception as exc:
            self.failed.emit("刷新失败：" + str(exc))


class ImportAdbWorker(QThread):
    progress = Signal(str)
    finished_ok = Signal(list)
    failed = Signal(str)

    def __init__(self, store: ProjectStore, adb: AdbClient, datasets: list[RemoteDataset], parent=None):
        super().__init__(parent)
        self.store = store
        self.adb = adb
        self.datasets = datasets

    def run(self) -> None:
        imported: list[DatasetRecord] = []
        try:
            for dataset in self.datasets:
                self.progress.emit("正在导入 " + dataset.dataset_id)
                try:
                    record = import_remote(self.store, self.adb, dataset, progress=self.progress.emit)
                    imported.append(record)
                except FileExistsError:
                    continue
            self.finished_ok.emit(imported)
        except TransferError as exc:
            self.failed.emit(str(exc))
        except Exception as exc:
            self.failed.emit("导入失败：" + str(exc))


class ImportZipWorker(QThread):
    finished_ok = Signal(object)
    failed = Signal(str)

    def __init__(self, store: ProjectStore, zip_path: str, parent=None):
        super().__init__(parent)
        self.store = store
        self.zip_path = zip_path

    def run(self) -> None:
        try:
            self.finished_ok.emit(import_zip(self.store, self.zip_path))
        except (TransferError, FileExistsError) as exc:
            self.failed.emit(str(exc))
        except Exception as exc:
            self.failed.emit("ZIP 导入失败：" + str(exc))


class LanConnectWorker(QThread):
    """后台连接手机局域网服务：GET /api/info + GET /api/datasets。"""

    finished_ok = Signal(dict, list)
    failed = Signal(str)

    def __init__(self, client: LanClient, parent=None):
        super().__init__(parent)
        self.client = client

    def run(self) -> None:
        try:
            info = self.client.info()
            datasets = self.client.datasets()
            self.finished_ok.emit(info, datasets)
        except LanError as exc:
            self.failed.emit(str(exc))
        except Exception as exc:
            self.failed.emit("连接局域网服务失败：" + str(exc))


class LanImportWorker(QThread):
    """后台逐个下载并导入勾选的局域网数据集（LanSource.fetch -> import_zip）。"""

    progress = Signal(str)
    finished_ok = Signal(list, list)
    failed = Signal(str)

    def __init__(self, store: ProjectStore, client: LanClient, datasets: list[LanDataset], parent=None):
        super().__init__(parent)
        self.store = store
        self.client = client
        self.datasets = datasets

    def run(self) -> None:
        if not self.datasets:
            self.failed.emit("未选择要导入的局域网数据集")
            return
        imported: list[DatasetRecord] = []
        errors: list[str] = []
        try:
            source = LanSource(self.store, self.client)
            for dataset in self.datasets:
                try:
                    record = source.fetch(dataset, progress=self.progress.emit)
                    imported.append(record)
                except FileExistsError:
                    errors.append(dataset.dataset_id + "：项目库中已存在（已跳过）")
                except LanError as exc:
                    errors.append(dataset.dataset_id + "：" + str(exc))
                except Exception as exc:
                    errors.append(dataset.dataset_id + "：导入失败 " + str(exc))
            self.finished_ok.emit(imported, errors)
        except Exception as exc:
            self.failed.emit("局域网导入失败：" + str(exc))


class StorageConnectWorker(QThread):
    """后台连接/刷新云存储：优先列远程前缀目录，前缀不存在时退回根目录。"""

    finished_ok = Signal(str, list)
    failed = Signal(str)

    def __init__(self, provider, prefix: str = "", parent=None):
        super().__init__(parent)
        self.provider = provider
        self.prefix = str(prefix or "").strip().strip("/")

    def run(self) -> None:
        try:
            items = None
            if self.prefix:
                try:
                    items = self.provider.list(self.prefix)
                except StorageNotFoundError:
                    items = None
            if items is None:
                items = self.provider.list("")
            name = str(getattr(self.provider, "name", getattr(self.provider, "provider_id", "云存储")))
            self.finished_ok.emit(name, items)
        except StorageError as exc:
            self.failed.emit(str(exc))
        except Exception as exc:
            self.failed.emit("连接云存储失败：" + str(exc))


class CloudUploadWorker(QThread):
    """后台把已导入数据集打包上传到云存储（CloudSync.upload_dataset）。"""

    progress = Signal(str)
    finished_ok = Signal(list, list)
    failed = Signal(str)

    def __init__(self, store: ProjectStore, provider, dataset_ids: list[str], remote_prefix: str = "", parent=None):
        super().__init__(parent)
        self.store = store
        self.provider = provider
        self.dataset_ids = list(dataset_ids)
        self.remote_prefix = remote_prefix

    def run(self) -> None:
        if not self.dataset_ids:
            self.failed.emit("未选择要上传的数据集")
            return
        sync = CloudSync(self.store, self.provider, remote_prefix=self.remote_prefix)
        records = []
        errors: list[str] = []
        for dataset_id in self.dataset_ids:
            try:
                records.append(sync.upload_dataset(dataset_id, progress=self.progress.emit))
            except Exception as exc:
                errors.append(dataset_id + "：" + str(exc))
        self.finished_ok.emit(records, errors)


class CloudDownloadWorker(QThread):
    """后台下载远程 ZIP 并 import_zip 入库（CloudSync.download_dataset）。"""

    progress = Signal(str)
    finished_ok = Signal(list, list)
    failed = Signal(str)

    def __init__(self, store: ProjectStore, provider, items: list[StorageItem], parent=None):
        super().__init__(parent)
        self.store = store
        self.provider = provider
        self.items = list(items)

    def run(self) -> None:
        if not self.items:
            self.failed.emit("未选择要下载的远程文件")
            return
        sync = CloudSync(self.store, self.provider)
        imported = []
        errors: list[str] = []
        for item in self.items:
            try:
                imported.append(sync.download_dataset(item.remote_path, progress=self.progress.emit))
            except FileExistsError:
                errors.append(item.remote_path + "：项目库中已存在（已跳过）")
            except Exception as exc:
                errors.append(item.remote_path + "：" + str(exc))
        self.finished_ok.emit(imported, errors)


class TransferCenterWidget(QWidget):
    def __init__(self, config: AppConfig | None = None, parent=None):
        super().__init__(parent)
        self.config = config or AppConfig.load()
        self.store = ProjectStore(default_project_root(self.config))
        self.adb = AdbClient()
        self.remote: list[RemoteDataset] = []
        self.lan_client: LanClient | None = None
        self.lan_datasets: list[LanDataset] = []
        self._lan_running = False
        self.storage_provider = None
        self.storage_items: list[StorageItem] = []
        self._storage_running = False
        self._storage_refresh_pending = False
        self._workers: list[QThread] = []
        self._build()
        self.refresh_imported()

    def _build(self) -> None:
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.NoFrame)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        scroll.setStyleSheet("QScrollArea { background: transparent; border: none; }")
        content = QWidget()
        root = QVBoxLayout(content)
        root.setContentsMargins(4, 4, 4, 4)
        root.setSpacing(14)

        eyebrow = QLabel("TRANSFER")
        eyebrow.setObjectName("Eyebrow")
        title = QLabel("传输中心")
        title.setObjectName("Title")
        subtitle = QLabel("手机采集数据导入 PC：A. USB/ADB、B. 局域网（Online 版）、C. ZIP 文件、D. 云存储（本地/WebDAV）")
        subtitle.setObjectName("Subtitle")
        root.addWidget(eyebrow)
        root.addWidget(title)
        root.addWidget(subtitle)

        # --- A: USB/ADB ---
        card_a = _card()
        layout_a = QVBoxLayout(card_a)
        layout_a.setContentsMargins(18, 16, 18, 16)
        row_a = QHBoxLayout()
        self.adb_status = QLabel("USB/ADB：未检测（点击刷新设备）")
        self.adb_status.setObjectName("Subtitle")
        row_a.addWidget(self.adb_status, 1)
        self.refresh_btn = QPushButton("刷新设备")
        self.refresh_btn.setObjectName("Ghost")
        self.refresh_btn.clicked.connect(self.refresh_devices)
        row_a.addWidget(self.refresh_btn)
        self.import_btn = QPushButton("导入选中")
        self.import_btn.clicked.connect(self.import_selected)
        row_a.addWidget(self.import_btn)
        layout_a.addLayout(row_a)
        self.remote_list = QListWidget()
        self.remote_list.setMinimumHeight(130)
        layout_a.addWidget(self.remote_list)
        root.addWidget(card_a)

        # --- B: LAN ---
        card_b = _card()
        layout_b = QVBoxLayout(card_b)
        layout_b.setContentsMargins(18, 16, 18, 16)
        layout_b.setSpacing(10)

        row_b = QHBoxLayout()
        self.lan_status = QLabel("局域网传输（B）：未连接。输入手机 App 上显示的 IP、端口和访问码后点击连接。")
        self.lan_status.setObjectName("Subtitle")
        self.lan_status.setWordWrap(True)
        row_b.addWidget(self.lan_status, 1)
        layout_b.addLayout(row_b)

        form_b = QHBoxLayout()
        form_b.setSpacing(8)
        form_b.addWidget(QLabel("IP"))
        self.lan_host_edit = QLineEdit()
        self.lan_host_edit.setPlaceholderText("手机 IP，如 192.168.1.23")
        self.lan_host_edit.setMinimumWidth(150)
        form_b.addWidget(self.lan_host_edit)
        form_b.addWidget(QLabel("端口"))
        self.lan_port_spin = QSpinBox()
        self.lan_port_spin.setRange(1, 65535)
        self.lan_port_spin.setValue(LAN_DEFAULT_PORT)
        self.lan_port_spin.setButtonSymbols(QSpinBox.NoButtons)
        self.lan_port_spin.setFixedWidth(84)
        form_b.addWidget(self.lan_port_spin)
        form_b.addWidget(QLabel("访问码"))
        self.lan_token_edit = QLineEdit()
        self.lan_token_edit.setPlaceholderText("手机 App 显示的访问码")
        self.lan_token_edit.setMinimumWidth(150)
        self.lan_token_edit.setClearButtonEnabled(True)
        form_b.addWidget(self.lan_token_edit)
        self.lan_connect_btn = QPushButton("连接")
        self.lan_connect_btn.clicked.connect(self.connect_lan)
        form_b.addWidget(self.lan_connect_btn)
        self.lan_disconnect_btn = QPushButton("断开")
        self.lan_disconnect_btn.setObjectName("Ghost")
        self.lan_disconnect_btn.setEnabled(False)
        self.lan_disconnect_btn.clicked.connect(self.disconnect_lan)
        form_b.addWidget(self.lan_disconnect_btn)
        form_b.addStretch(1)
        layout_b.addLayout(form_b)

        self.lan_list = QListWidget()
        self.lan_list.setMinimumHeight(110)
        layout_b.addWidget(self.lan_list)

        foot_b = QHBoxLayout()
        self.lan_progress = QProgressBar()
        self.lan_progress.setRange(0, 100)
        self.lan_progress.setValue(0)
        self.lan_progress.setTextVisible(False)
        self.lan_progress.setFixedHeight(8)
        foot_b.addWidget(self.lan_progress, 1)
        self.lan_import_btn = QPushButton("导入选中")
        self.lan_import_btn.setEnabled(False)
        self.lan_import_btn.clicked.connect(self.import_lan_selected)
        foot_b.addWidget(self.lan_import_btn)
        layout_b.addLayout(foot_b)
        root.addWidget(card_b)

        # --- C: ZIP ---
        card_c = _card()
        layout_c = QVBoxLayout(card_c)
        layout_c.setContentsMargins(18, 16, 18, 16)
        row_c = QHBoxLayout()
        self.zip_status = QLabel("ZIP 导入：选择手机导出的会话 ZIP（SAF 导出）")
        self.zip_status.setObjectName("Subtitle")
        row_c.addWidget(self.zip_status, 1)
        zip_btn = QPushButton("选择 ZIP 文件")
        zip_btn.setObjectName("Ghost")
        zip_btn.clicked.connect(self.choose_zip)
        row_c.addWidget(zip_btn)
        layout_c.addLayout(row_c)
        root.addWidget(card_c)

        # --- D: cloud storage ---
        card_d = _card()
        layout_d = QVBoxLayout(card_d)
        layout_d.setContentsMargins(18, 16, 18, 16)
        layout_d.setSpacing(10)

        row_d = QHBoxLayout()
        self.storage_status = QLabel("云存储（D）：选择 Provider 后连接。OSS/百度网盘需配置凭据（后续接入）。")
        self.storage_status.setObjectName("Subtitle")
        self.storage_status.setWordWrap(True)
        row_d.addWidget(self.storage_status, 1)
        layout_d.addLayout(row_d)

        provider_row = QHBoxLayout()
        provider_row.setSpacing(8)
        provider_row.addWidget(QLabel("Provider"))
        self.storage_provider_combo = QComboBox()
        self.storage_provider_combo.addItem("本地文件夹（离线共享）", "local")
        self.storage_provider_combo.addItem("WebDAV", "webdav")
        self.storage_provider_combo.addItem("阿里云 OSS（需配置凭据，后续）", "oss")
        self.storage_provider_combo.addItem("百度网盘（需配置凭据，后续）", "baidu")
        self.storage_provider_combo.setMinimumWidth(240)
        self.storage_provider_combo.currentIndexChanged.connect(self._on_storage_provider_changed)
        provider_row.addWidget(self.storage_provider_combo)
        provider_row.addWidget(QLabel("远程前缀"))
        self.storage_prefix_edit = QLineEdit()
        self.storage_prefix_edit.setPlaceholderText("可选，如 sensorlab/")
        self.storage_prefix_edit.setMinimumWidth(140)
        provider_row.addWidget(self.storage_prefix_edit)
        self.storage_connect_btn = QPushButton("连接/测试")
        self.storage_connect_btn.clicked.connect(self.connect_storage)
        provider_row.addWidget(self.storage_connect_btn)
        self.storage_disconnect_btn = QPushButton("断开")
        self.storage_disconnect_btn.setObjectName("Ghost")
        self.storage_disconnect_btn.setEnabled(False)
        self.storage_disconnect_btn.clicked.connect(self.disconnect_storage)
        provider_row.addWidget(self.storage_disconnect_btn)
        provider_row.addStretch(1)
        layout_d.addLayout(provider_row)

        self.storage_local_row = QWidget()
        local_row_layout = QHBoxLayout(self.storage_local_row)
        local_row_layout.setContentsMargins(0, 0, 0, 0)
        local_row_layout.setSpacing(8)
        local_row_layout.addWidget(QLabel("共享目录"))
        self.storage_local_edit = QLineEdit()
        self.storage_local_edit.setPlaceholderText("选择或输入本地共享目录（如 D:\\SensorLabShare）")
        local_row_layout.addWidget(self.storage_local_edit, 1)
        self.storage_browse_btn = QPushButton("浏览...")
        self.storage_browse_btn.setObjectName("Ghost")
        self.storage_browse_btn.clicked.connect(self.choose_storage_local_dir)
        local_row_layout.addWidget(self.storage_browse_btn)
        layout_d.addWidget(self.storage_local_row)

        self.storage_webdav_row = QWidget()
        webdav_row_layout = QHBoxLayout(self.storage_webdav_row)
        webdav_row_layout.setContentsMargins(0, 0, 0, 0)
        webdav_row_layout.setSpacing(8)
        webdav_row_layout.addWidget(QLabel("URL"))
        self.storage_webdav_url = QLineEdit()
        self.storage_webdav_url.setPlaceholderText("https://dav.example.com/remote.php/dav/files/user/")
        self.storage_webdav_url.setMinimumWidth(260)
        webdav_row_layout.addWidget(self.storage_webdav_url, 1)
        webdav_row_layout.addWidget(QLabel("用户名"))
        self.storage_webdav_user = QLineEdit()
        self.storage_webdav_user.setFixedWidth(110)
        webdav_row_layout.addWidget(self.storage_webdav_user)
        webdav_row_layout.addWidget(QLabel("密码"))
        self.storage_webdav_password = QLineEdit()
        self.storage_webdav_password.setEchoMode(QLineEdit.Password)
        self.storage_webdav_password.setFixedWidth(110)
        webdav_row_layout.addWidget(self.storage_webdav_password)
        layout_d.addWidget(self.storage_webdav_row)

        self.storage_pending_label = QLabel()
        self.storage_pending_label.setObjectName("Subtitle")
        self.storage_pending_label.setWordWrap(True)
        self.storage_pending_label.setVisible(False)
        layout_d.addWidget(self.storage_pending_label)

        self.storage_list = QListWidget()
        self.storage_list.setMinimumHeight(100)
        layout_d.addWidget(self.storage_list)

        foot_d = QHBoxLayout()
        self.storage_progress = QProgressBar()
        self.storage_progress.setRange(0, 100)
        self.storage_progress.setValue(0)
        self.storage_progress.setTextVisible(False)
        self.storage_progress.setFixedHeight(8)
        foot_d.addWidget(self.storage_progress, 1)
        self.storage_upload_btn = QPushButton("上传选中数据集")
        self.storage_upload_btn.setEnabled(False)
        self.storage_upload_btn.clicked.connect(self.upload_selected_datasets)
        foot_d.addWidget(self.storage_upload_btn)
        self.storage_download_btn = QPushButton("下载并导入")
        self.storage_download_btn.setEnabled(False)
        self.storage_download_btn.clicked.connect(self.download_selected_storage_items)
        foot_d.addWidget(self.storage_download_btn)
        layout_d.addLayout(foot_d)

        storage_hint = QLabel("上传：在下方“已导入数据集”中选中一行或多行（Ctrl/Shift）后点击“上传选中数据集”；下载：勾选远程 ZIP 后点击“下载并导入”。")
        storage_hint.setObjectName("Subtitle")
        storage_hint.setWordWrap(True)
        layout_d.addWidget(storage_hint)
        root.addWidget(card_d)

        # --- imported datasets ---
        imported_card = _card()
        layout_i = QVBoxLayout(imported_card)
        layout_i.setContentsMargins(18, 16, 18, 16)
        row_i = QHBoxLayout()
        row_i.addWidget(QLabel("已导入数据集"), 1)
        open_btn = QPushButton("打开项目目录")
        open_btn.setObjectName("Ghost")
        open_btn.clicked.connect(self.open_project_dir)
        row_i.addWidget(open_btn)
        refresh_btn = QPushButton("刷新列表")
        refresh_btn.setObjectName("Ghost")
        refresh_btn.clicked.connect(self.refresh_imported)
        row_i.addWidget(refresh_btn)
        layout_i.addLayout(row_i)
        self.imported_table = QTableWidget(0, 5)
        self.imported_table.setHorizontalHeaderLabels(["数据集", "类型", "来源", "大小", "导入时间"])
        self.imported_table.horizontalHeader().setStretchLastSection(True)
        self.imported_table.verticalHeader().setVisible(False)
        self.imported_table.setMinimumHeight(180)
        self.imported_table.setSelectionBehavior(QTableWidget.SelectRows)
        self.imported_table.setSelectionMode(QTableWidget.ExtendedSelection)
        self.imported_table.setEditTriggers(QTableWidget.NoEditTriggers)
        layout_i.addWidget(self.imported_table)
        root.addWidget(imported_card)

        note = QLabel("D 通道上传会把已导入数据集打包为 {dataset_id}.zip（保留 manifest、排除旧回执），在另一端下载后走同一 import_zip 校验入库。")
        note.setObjectName("Subtitle")
        note.setWordWrap(True)
        root.addWidget(note)
        root.addStretch(1)

        scroll.setWidget(content)
        outer.addWidget(scroll)
        self._on_storage_provider_changed()

    def _set_busy(self, busy: bool) -> None:
        self.refresh_btn.setEnabled(not busy)
        self.import_btn.setEnabled(not busy and bool(self.remote))

    def _track(self, worker: QThread) -> None:
        self._workers.append(worker)
        worker.finished.connect(lambda: self._workers.remove(worker) if worker in self._workers else None)

    # -- A: USB/ADB -------------------------------------------------------
    def refresh_devices(self) -> None:
        self._set_busy(True)
        self.adb_status.setText("USB/ADB：正在检测...")
        worker = RefreshWorker(self.adb, self)
        worker.finished_ok.connect(self._on_devices)
        worker.failed.connect(self._on_error)
        worker.finished.connect(lambda: self._set_busy(False))
        self._track(worker)
        worker.start()

    def _on_devices(self, datasets: list, message: str) -> None:
        self.remote = datasets
        self.adb_status.setText(message)
        self.remote_list.clear()
        for dataset in datasets:
            item = QListWidgetItem(dataset.label)
            item.setFlags(item.flags() | Qt.ItemIsUserCheckable)
            item.setCheckState(Qt.Unchecked)
            item.setData(Qt.UserRole, dataset)
            self.remote_list.addItem(item)

    def import_selected(self) -> None:
        selected: list[RemoteDataset] = []
        for index in range(self.remote_list.count()):
            item = self.remote_list.item(index)
            if item.checkState() == Qt.Checked:
                dataset = item.data(Qt.UserRole)
                if dataset is not None:
                    selected.append(dataset)
        if not selected:
            QMessageBox.information(self, "未选择数据集", "请先勾选要导入的数据集。")
            return
        self._set_busy(True)
        self.adb_status.setText("正在导入 " + str(len(selected)) + " 个数据集...")
        worker = ImportAdbWorker(self.store, self.adb, selected, self)
        worker.progress.connect(lambda text: self.adb_status.setText(text))
        worker.finished_ok.connect(self._on_import_done)
        worker.failed.connect(self._on_error)
        worker.finished.connect(lambda: self._set_busy(False))
        self._track(worker)
        worker.start()

    # -- B: LAN -----------------------------------------------------------
    def _set_lan_controls(self) -> None:
        connected = self.lan_client is not None
        idle = not self._lan_running
        self.lan_connect_btn.setEnabled(idle and not connected)
        self.lan_disconnect_btn.setEnabled(idle and connected)
        self.lan_import_btn.setEnabled(idle and connected and bool(self.lan_datasets))
        for widget in (self.lan_host_edit, self.lan_port_spin, self.lan_token_edit):
            widget.setEnabled(idle and not connected)

    def _begin_lan_task(self, message: str) -> None:
        self._lan_running = True
        self._set_lan_controls()
        self.lan_progress.setRange(0, 0)
        self.lan_status.setText(message)

    def _end_lan_task(self) -> None:
        self._lan_running = False
        self.lan_progress.setRange(0, 100)
        self.lan_progress.setValue(0)
        self._set_lan_controls()

    def _lan_inputs(self) -> tuple[str, int, str] | None:
        host = self.lan_host_edit.text().strip()
        token = self.lan_token_edit.text().strip()
        port = int(self.lan_port_spin.value())
        if "://" in host:
            host = host.split("://", 1)[1]
        host = host.strip().strip("/")
        if host.count(":") == 1 and not host.startswith("["):
            maybe_host, maybe_port = host.rsplit(":", 1)
            if maybe_port.isdigit() and maybe_host:
                host, port = maybe_host, int(maybe_port)
                self.lan_port_spin.setValue(port)
        if not host:
            self.lan_status.setText("请输入手机 IP 地址（例如 192.168.1.23）")
            self.lan_host_edit.setFocus()
            return None
        if not token:
            self.lan_status.setText("请输入手机 App 显示的访问码")
            self.lan_token_edit.setFocus()
            return None
        return host, port, token

    def connect_lan(self) -> None:
        if self._lan_running or self.lan_client is not None:
            return
        values = self._lan_inputs()
        if values is None:
            return
        host, port, token = values
        try:
            client = LanClient(host=host, port=port, token=token, timeout=LAN_CONNECT_TIMEOUT)
        except LanError as exc:
            self.lan_status.setText(str(exc))
            return
        self.lan_client = client
        self.lan_datasets = []
        self.lan_list.clear()
        self._begin_lan_task("正在连接 %s:%d ..." % (host, port))
        worker = LanConnectWorker(client, self)
        worker.finished_ok.connect(self._on_lan_connected)
        worker.failed.connect(self._on_lan_connect_failed)
        worker.finished.connect(self._end_lan_task)
        self._track(worker)
        worker.start()

    def _on_lan_connected(self, info: dict, datasets: list) -> None:
        self.lan_datasets = list(datasets)
        self.lan_list.clear()
        for dataset in self.lan_datasets:
            item = QListWidgetItem(dataset.label)
            item.setFlags(item.flags() | Qt.ItemIsUserCheckable)
            item.setCheckState(Qt.Unchecked)
            item.setData(Qt.UserRole, dataset)
            self.lan_list.addItem(item)
        device = str(info.get("device") or "手机")
        app_version = str(info.get("app_version") or "")
        version = ("（" + app_version + "）") if app_version else ""
        if self.lan_datasets:
            self.lan_status.setText(
                "已连接 %s%s，发现 %d 个数据集；勾选后点击“导入选中”。"
                % (device, version, len(self.lan_datasets))
            )
        else:
            self.lan_status.setText("已连接 %s%s，但手机端暂无可下载数据集。" % (device, version))
        self._set_lan_controls()

    def _on_lan_connect_failed(self, message: str) -> None:
        self.lan_client = None
        self.lan_datasets = []
        self.lan_list.clear()
        self.lan_status.setText(message)
        QMessageBox.warning(self, "局域网连接失败", message)

    def disconnect_lan(self) -> None:
        if self._lan_running:
            return
        self.lan_client = None
        self.lan_datasets = []
        self.lan_list.clear()
        self.lan_status.setText("局域网传输（B）：未连接。")
        self._set_lan_controls()

    def import_lan_selected(self) -> None:
        if self.lan_client is None or self._lan_running:
            return
        selected: list[LanDataset] = []
        for index in range(self.lan_list.count()):
            item = self.lan_list.item(index)
            if item.checkState() == Qt.Checked:
                dataset = item.data(Qt.UserRole)
                if isinstance(dataset, LanDataset):
                    selected.append(dataset)
        if not selected:
            QMessageBox.information(self, "未选择数据集", "请先勾选要导入的局域网数据集。")
            return
        self._begin_lan_task("正在导入 %d 个局域网数据集..." % len(selected))
        worker = LanImportWorker(self.store, self.lan_client, selected, self)
        worker.progress.connect(self.lan_status.setText)
        worker.finished_ok.connect(self._on_lan_import_done)
        worker.failed.connect(self._on_lan_import_failed)
        worker.finished.connect(self._end_lan_task)
        self._track(worker)
        worker.start()

    def _on_lan_import_done(self, imported: list, errors: list) -> None:
        if imported:
            message = "局域网导入完成：%d 个数据集已入库" % len(imported)
            if errors:
                message += "，%d 个失败/跳过" % len(errors)
            self.lan_status.setText(message)
            self.refresh_imported()
        else:
            message = "局域网导入失败：" + ("；".join(str(item) for item in errors) or "未导入任何数据集")
            self.lan_status.setText(message)
        if errors:
            detail = "\n".join(str(item) for item in errors[:8])
            if len(errors) > 8:
                detail += "\n...（共 %d 条）" % len(errors)
            QMessageBox.warning(self, "部分数据集未导入" if imported else "局域网导入失败", detail)

    def _on_lan_import_failed(self, message: str) -> None:
        self.lan_status.setText(message)
        QMessageBox.warning(self, "局域网导入失败", message)

    # -- C: ZIP -----------------------------------------------------------
    def choose_zip(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "选择会话 ZIP", str(Path.home()), "ZIP 文件 (*.zip)")
        if not path:
            return
        self.zip_status.setText("正在导入 ZIP：" + Path(path).name)
        worker = ImportZipWorker(self.store, path, self)
        worker.finished_ok.connect(self._on_zip_done)
        worker.failed.connect(lambda message: (self.zip_status.setText(message), self._on_error(message)))
        self._track(worker)
        worker.start()

    def _on_zip_done(self, record: DatasetRecord) -> None:
        self.zip_status.setText("ZIP 导入完成：" + record.dataset_id)
        self.refresh_imported()

    # -- D: cloud storage -------------------------------------------------
    def _storage_provider_id(self) -> str:
        return str(self.storage_provider_combo.currentData() or "local")

    def _on_storage_provider_changed(self, *_args) -> None:
        provider_id = self._storage_provider_id()
        self.storage_local_row.setVisible(provider_id == "local")
        self.storage_webdav_row.setVisible(provider_id == "webdav")
        pending = provider_id in ("oss", "baidu")
        self.storage_pending_label.setVisible(pending)
        if pending:
            name = "阿里云 OSS" if provider_id == "oss" else "百度网盘"
            self.storage_pending_label.setText(
                name + "：需配置 AccessKey/AppKey 等凭据，后续接入；当前不会伪造上传成功。"
            )
        self._reset_storage_connection()
        self.storage_status.setText(self._storage_idle_text())
        self._set_storage_controls()

    def _storage_idle_text(self) -> str:
        provider_id = self._storage_provider_id()
        if provider_id == "local":
            return "云存储（D）：本地文件夹共享。选择目录后点击“连接/测试”。"
        if provider_id == "webdav":
            return "云存储（D）：WebDAV。填写 URL/用户名/密码后点击“连接/测试”。"
        if provider_id == "oss":
            return "云存储（D）：阿里云 OSS 需配置凭据（后续接入），当前不可用。"
        return "云存储（D）：百度网盘需配置凭据（后续接入），当前不可用。"

    def _reset_storage_connection(self) -> None:
        self.storage_provider = None
        self.storage_items = []
        self.storage_list.clear()

    def _storage_config_widgets(self) -> tuple:
        return (
            self.storage_prefix_edit,
            self.storage_local_edit,
            self.storage_browse_btn,
            self.storage_webdav_url,
            self.storage_webdav_user,
            self.storage_webdav_password,
        )

    def _set_storage_controls(self) -> None:
        provider_id = self._storage_provider_id()
        pending = provider_id in ("oss", "baidu")
        connected = self.storage_provider is not None
        idle = not self._storage_running
        self.storage_provider_combo.setEnabled(idle and not connected)
        self.storage_connect_btn.setEnabled(idle and not connected and not pending)
        self.storage_disconnect_btn.setEnabled(idle and connected)
        self.storage_upload_btn.setEnabled(idle and connected and not pending)
        self.storage_download_btn.setEnabled(idle and connected and not pending)
        for widget in self._storage_config_widgets():
            widget.setEnabled(idle and not connected and not pending)
        if not self._storage_running:
            self.storage_progress.setRange(0, 100)
            self.storage_progress.setValue(0)

    def _begin_storage_task(self, message: str) -> None:
        self._storage_running = True
        self._set_storage_controls()
        self.storage_progress.setRange(0, 0)
        self.storage_status.setText(message)

    def _end_storage_task(self) -> None:
        self._storage_running = False
        self.storage_progress.setRange(0, 100)
        self.storage_progress.setValue(0)
        self._set_storage_controls()
        if self._storage_refresh_pending:
            self._storage_refresh_pending = False
            if self.storage_provider is not None:
                self.refresh_storage()

    def _storage_remote_prefix(self) -> str:
        return self.storage_prefix_edit.text().strip()

    def choose_storage_local_dir(self) -> None:
        path = QFileDialog.getExistingDirectory(
            self,
            "选择云共享目录",
            self.storage_local_edit.text().strip() or str(Path.home()),
        )
        if path:
            self.storage_local_edit.setText(path)

    def _build_storage_provider(self):
        provider_id = self._storage_provider_id()
        if provider_id == "local":
            root = self.storage_local_edit.text().strip()
            if not root:
                self.storage_status.setText("请先选择本地共享目录（或点击“浏览...”）。")
                self.storage_local_edit.setFocus()
                return None
            try:
                return LocalFolderProvider(root)
            except StorageError as exc:
                self.storage_status.setText(str(exc))
                return None
        if provider_id == "webdav":
            url = self.storage_webdav_url.text().strip()
            if not url:
                self.storage_status.setText("请填写 WebDAV 地址（http:// 或 https://）。")
                self.storage_webdav_url.setFocus()
                return None
            try:
                return WebDavProvider(
                    url,
                    self.storage_webdav_user.text().strip(),
                    self.storage_webdav_password.text(),
                    timeout=STORAGE_CONNECT_TIMEOUT,
                )
            except StorageError as exc:
                self.storage_status.setText(str(exc))
                return None
        self.storage_status.setText(self._storage_idle_text())
        return None

    def connect_storage(self) -> None:
        if self._storage_running or self.storage_provider is not None:
            return
        if self._storage_provider_id() in ("oss", "baidu"):
            self.storage_status.setText(self._storage_idle_text())
            return
        provider = self._build_storage_provider()
        if provider is None:
            return
        self.storage_provider = provider
        self.storage_items = []
        self.storage_list.clear()
        self._begin_storage_task("正在连接云存储：%s ..." % getattr(provider, "name", "provider"))
        worker = StorageConnectWorker(provider, self._storage_remote_prefix(), self)
        worker.finished_ok.connect(self._on_storage_connected)
        worker.failed.connect(self._on_storage_connect_failed)
        worker.finished.connect(self._end_storage_task)
        self._track(worker)
        worker.start()

    def _storage_label(self, item: StorageItem) -> str:
        if item.is_dir:
            return "[目录] " + item.remote_path
        if item.size >= 100000:
            size = "%.1f MB" % (item.size / 1e6)
        else:
            size = "%d B" % item.size
        return "%s · %s" % (item.remote_path, size)

    def _on_storage_connected(self, name: str, items: list) -> None:
        self.storage_items = list(items)
        self.storage_list.clear()
        for item in self.storage_items:
            entry = QListWidgetItem(self._storage_label(item))
            entry.setData(Qt.UserRole, item)
            if not item.is_dir:
                entry.setFlags(entry.flags() | Qt.ItemIsUserCheckable)
                entry.setCheckState(Qt.Unchecked)
            self.storage_list.addItem(entry)
        prefix = self._storage_remote_prefix()
        message = "已连接 %s，远程条目 %d 个" % (name, len(self.storage_items))
        if prefix:
            message += "（上传前缀：%s）" % prefix
        message += "。勾选远程 ZIP 可下载并导入。"
        self.storage_status.setText(message)
        self._set_storage_controls()

    def _on_storage_connect_failed(self, message: str) -> None:
        self.storage_provider = None
        self.storage_items = []
        self.storage_list.clear()
        self.storage_status.setText(message)
        QMessageBox.warning(self, "云存储连接失败", message)

    def _on_storage_refresh_failed(self, message: str) -> None:
        self.storage_status.setText(message)
        QMessageBox.warning(self, "云存储刷新失败", message)

    def refresh_storage(self) -> None:
        if self.storage_provider is None or self._storage_running:
            return
        self._begin_storage_task("正在刷新云存储列表...")
        worker = StorageConnectWorker(self.storage_provider, self._storage_remote_prefix(), self)
        worker.finished_ok.connect(self._on_storage_connected)
        worker.failed.connect(self._on_storage_refresh_failed)
        worker.finished.connect(self._end_storage_task)
        self._track(worker)
        worker.start()

    def disconnect_storage(self) -> None:
        if self._storage_running:
            return
        self._reset_storage_connection()
        self.storage_status.setText(self._storage_idle_text())
        self._set_storage_controls()

    def _selected_imported_ids(self) -> list[str]:
        ids: list[str] = []
        table = self.imported_table
        selection = table.selectionModel()
        if selection is not None:
            for index in selection.selectedRows():
                item = table.item(index.row(), 0)
                if item is not None and item.text() and item.text() not in ids:
                    ids.append(item.text())
        return ids

    def upload_selected_datasets(self) -> None:
        if self.storage_provider is None or self._storage_running:
            return
        dataset_ids = self._selected_imported_ids()
        if not dataset_ids:
            QMessageBox.information(
                self,
                "未选择数据集",
                "请先在下方“已导入数据集”中选中要上传的数据集（可 Ctrl/Shift 多选）。",
            )
            return
        self._begin_storage_task("正在上传 %d 个数据集到云存储..." % len(dataset_ids))
        worker = CloudUploadWorker(
            self.store,
            self.storage_provider,
            dataset_ids,
            self._storage_remote_prefix(),
            self,
        )
        worker.progress.connect(self.storage_status.setText)
        worker.finished_ok.connect(self._on_storage_upload_done)
        worker.failed.connect(self._on_storage_task_failed)
        worker.finished.connect(self._end_storage_task)
        self._track(worker)
        worker.start()

    def _on_storage_upload_done(self, records: list, errors: list) -> None:
        if records:
            message = "云上传完成：%d 个数据集" % len(records)
            if errors:
                message += "，%d 个失败" % len(errors)
            self.storage_status.setText(message)
            self._storage_refresh_pending = True
        else:
            self.storage_status.setText(
                "云上传失败：" + ("；".join(str(item) for item in errors) or "未上传任何数据集")
            )
        if errors:
            self._show_storage_errors("云上传失败" if not records else "部分数据集未上传", errors)

    def download_selected_storage_items(self) -> None:
        if self.storage_provider is None or self._storage_running:
            return
        selected: list[StorageItem] = []
        for index in range(self.storage_list.count()):
            entry = self.storage_list.item(index)
            if entry.checkState() != Qt.Checked:
                continue
            payload = entry.data(Qt.UserRole)
            if isinstance(payload, StorageItem) and not payload.is_dir:
                selected.append(payload)
        if not selected:
            QMessageBox.information(self, "未选择远程文件", "请先勾选要下载并导入的远程 ZIP。")
            return
        self._begin_storage_task("正在下载 %d 个远程数据包..." % len(selected))
        worker = CloudDownloadWorker(self.store, self.storage_provider, selected, self)
        worker.progress.connect(self.storage_status.setText)
        worker.finished_ok.connect(self._on_storage_download_done)
        worker.failed.connect(self._on_storage_task_failed)
        worker.finished.connect(self._end_storage_task)
        self._track(worker)
        worker.start()

    def _on_storage_download_done(self, imported: list, errors: list) -> None:
        if imported:
            message = "云导入完成：%d 个数据集已入库" % len(imported)
            if errors:
                message += "，%d 个失败/跳过" % len(errors)
            self.storage_status.setText(message)
            self.refresh_imported()
        else:
            self.storage_status.setText(
                "云导入失败：" + ("；".join(str(item) for item in errors) or "未导入任何数据集")
            )
        if errors:
            self._show_storage_errors("云导入失败" if not imported else "部分数据集未导入", errors)

    def _show_storage_errors(self, title: str, errors: list) -> None:
        detail = "\n".join(str(item) for item in errors[:8])
        if len(errors) > 8:
            detail += "\n...（共 %d 条）" % len(errors)
        QMessageBox.warning(self, title, detail)

    def _on_storage_task_failed(self, message: str) -> None:
        self.storage_status.setText(message)
        QMessageBox.warning(self, "云存储操作失败", message)

    def _on_import_done(self, records: list) -> None:
        if records:
            self.adb_status.setText("导入完成：" + str(len(records)) + " 个数据集")
        else:
            self.adb_status.setText("没有新数据集（可能已存在）")
        self.refresh_imported()

    def _on_error(self, message: str) -> None:
        self.adb_status.setText(message)
        QMessageBox.warning(self, "传输失败", message)

    def refresh_imported(self) -> None:
        records = self.store.list()
        self.imported_table.setRowCount(0)
        for record in records:
            row = self.imported_table.rowCount()
            self.imported_table.insertRow(row)
            self.imported_table.setItem(row, 0, QTableWidgetItem(record.dataset_id))
            self.imported_table.setItem(row, 1, QTableWidgetItem("标定" if record.kind == "calibration" else "会话"))
            self.imported_table.setItem(row, 2, QTableWidgetItem(record.source))
            self.imported_table.setItem(row, 3, QTableWidgetItem("%.1f MB" % (record.total_bytes / 1e6)))
            self.imported_table.setItem(row, 4, QTableWidgetItem(record.imported_at))

    def open_project_dir(self) -> None:
        os.startfile(str(self.store.root))  # type: ignore[attr-defined]
