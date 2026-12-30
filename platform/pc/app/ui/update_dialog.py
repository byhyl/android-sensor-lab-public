"""Non-blocking Windows update check and installer handoff."""

from __future__ import annotations

from pathlib import Path
import shutil
import subprocess
import sys

from PySide6.QtCore import Qt, QThread, Signal
from PySide6.QtWidgets import QDialog, QHBoxLayout, QLabel, QProgressBar, QPushButton, QVBoxLayout

from ..build_info import UPDATE_BASE, VERSION
from ..windows_updates import Release, UpdateClient


class UpdateWorker(QThread):
    result = Signal(object)
    failed = Signal(str)
    progress = Signal(int)

    def __init__(self, release: Release | None, parent):
        super().__init__(parent)
        self.release = release

    def run(self):
        try:
            client = UpdateClient(UPDATE_BASE)
            result = client.check() if self.release is None else client.download(self.release, self.progress.emit)
            self.result.emit(result)
        except (OSError, ValueError) as error:
            self.failed.emit(f"更新失败：{error}")


class UpdateDialog(QDialog):
    def __init__(self, parent):
        super().__init__(parent)
        self.setWindowTitle("SensorLab 客户端更新")
        self.setMinimumWidth(380)
        self.release = None
        self.installer = None
        self.worker = None

        self.status = QLabel(f"当前版本 {VERSION}")
        self.status.setTextFormat(Qt.PlainText)
        self.status.setWordWrap(True)
        self.progress = QProgressBar()
        self.progress.hide()
        self.action = QPushButton("检查更新")
        self.action.clicked.connect(self._next)
        self.close_button = QPushButton("关闭")
        self.close_button.clicked.connect(self.reject)

        buttons = QHBoxLayout()
        buttons.addStretch()
        buttons.addWidget(self.close_button)
        buttons.addWidget(self.action)
        layout = QVBoxLayout(self)
        layout.addWidget(self.status)
        layout.addWidget(self.progress)
        layout.addLayout(buttons)
        self._next()

    def _next(self):
        if self.installer is not None:
            try:
                subprocess.Popen([str(self.installer)], close_fds=True)
            except OSError as error:
                self.status.setText(f"无法启动安装程序：{error}")
                return
            self.installer = None
            self.accept()
            return
        self.action.setEnabled(False)
        self.close_button.setEnabled(False)
        self.status.setText("正在检查更新…" if self.release is None else "正在下载并验证安装包…")
        if self.release is not None:
            self.progress.setValue(0)
            self.progress.show()
        self.worker = UpdateWorker(self.release, self)
        self.worker.result.connect(self._result)
        self.worker.failed.connect(self._failure)
        self.worker.progress.connect(self.progress.setValue)
        self.worker.finished.connect(self._finished)
        self.worker.start()

    def _result(self, result):
        if isinstance(result, Release):
            self.release = result
            self.status.setText(f"发现新版本 {result.version}，当前版本 {VERSION}。")
        elif isinstance(result, Path):
            self.installer = result
            self.status.setText("安装包已通过校验。打开安装程序后，请保存工作并按提示完成安装。")
        else:
            self.status.setText(f"当前已是最新版本（{VERSION}）。")

    def _failure(self, message: str):
        self.progress.hide()
        self.status.setText(message)

    def _finished(self):
        self.worker.deleteLater()
        self.worker = None
        self.close_button.setEnabled(True)
        self.action.setEnabled(True)
        self.action.setText("打开安装程序" if self.installer else "下载更新" if self.release else "检查更新")

    def done(self, result):
        if self.worker is not None:
            return
        if self.installer is not None:
            shutil.rmtree(self.installer.parent, ignore_errors=True)
        super().done(result)


def updates_available() -> bool:
    return sys.platform == "win32" and bool(UPDATE_BASE)


def open_update_dialog(parent):
    dialog = UpdateDialog(parent)
    dialog.exec()
    dialog.deleteLater()
