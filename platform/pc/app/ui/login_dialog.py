"""Login / registration dialog."""

from __future__ import annotations

from PySide6.QtCore import Qt
from PySide6.QtWidgets import (
    QApplication,
    QComboBox,
    QDialog,
    QFormLayout,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMessageBox,
    QPushButton,
    QTabWidget,
    QVBoxLayout,
    QWidget,
)

from ..api import ApiError
from ..session import Session
from .theme import apply_theme
from .trajectory_preview import TrajectoryView
from .update_dialog import open_update_dialog, updates_available


class LoginDialog(QDialog):
    def __init__(self, session: Session, parent=None):
        super().__init__(parent)
        self.session = session
        self.setWindowTitle("SensorLab 账号登录")
        self.resize(820, 510)
        self.setMinimumWidth(675)
        self.setObjectName("LoginDialog")

        shell = QHBoxLayout(self)
        shell.setContentsMargins(18, 18, 18, 18)
        shell.setSpacing(16)
        visual = QFrame()
        visual.setObjectName("Hero")
        visual_layout = QVBoxLayout(visual)
        visual_layout.setContentsMargins(24, 26, 24, 24)
        visual_layout.setSpacing(11)
        mark = QLabel("SL")
        mark.setObjectName("BrandMark")
        mark.setAlignment(Qt.AlignCenter)
        mark.setFixedSize(43, 43)
        visual_layout.addWidget(mark)
        product = QLabel("SensorLab")
        product.setObjectName("Title")
        visual_layout.addWidget(product)
        workbench = QLabel("传感器后处理工作台")
        workbench.setObjectName("Subtitle")
        visual_layout.addWidget(workbench)
        visual_layout.addStretch(1)
        visual_layout.addWidget(TrajectoryView(illustration=True), 3)
        shell.addWidget(visual, 1)

        form = QFrame()
        form.setObjectName("FormCard")
        layout = QVBoxLayout(form)
        layout.setContentsMargins(22, 24, 22, 20)
        layout.setSpacing(9)
        heading = QLabel("欢迎使用")
        heading.setObjectName("Title")
        layout.addWidget(heading)
        caption = QLabel("使用 SensorLab 账号登录，与 Android 共用授权。")
        caption.setObjectName("Subtitle")
        caption.setWordWrap(True)
        layout.addWidget(caption)

        self.tabs = QTabWidget()
        self.tabs.setObjectName("AuthTabs")
        self.tabs.addTab(self._build_login_tab(), "登录")
        self.tabs.addTab(self._build_register_tab(), "注册")
        self.tabs.setMaximumHeight(177)
        self.tabs.currentChanged.connect(lambda index: self.tabs.setMaximumHeight(177 if index == 0 else 16777215))
        layout.addWidget(self.tabs)

        connection = QPushButton("连接设置")
        connection.setObjectName("Ghost")
        connection.setCheckable(True)
        connection.setAutoDefault(False)
        server_row = QWidget()
        server_layout = QFormLayout(server_row)
        server_layout.setContentsMargins(0, 0, 0, 0)
        self.server_edit = QLineEdit(self.session.config.api_base)
        self.server_edit.setAccessibleName("服务器地址")
        server_layout.addRow("服务器地址", self.server_edit)
        server_row.hide()
        connection.toggled.connect(server_row.setVisible)
        layout.addWidget(server_row)

        self.status = QLabel("")
        self.status.setObjectName("Subtitle")
        self.status.setTextFormat(Qt.PlainText)
        self.status.setWordWrap(True)
        layout.addWidget(self.status)
        layout.addStretch()
        controls = QHBoxLayout()
        controls.addWidget(connection)
        theme = QComboBox()
        theme.setAccessibleName("登录页主题")
        theme.addItem("浅色", "light")
        theme.addItem("深色", "dark")
        theme.setCurrentIndex(1 if session.config.theme == "dark" else 0)
        theme.currentIndexChanged.connect(lambda: self._set_theme(theme.currentData()))
        controls.addWidget(theme)
        if updates_available():
            update_button = QPushButton("检查更新")
            update_button.setObjectName("Ghost")
            update_button.setAutoDefault(False)
            update_button.clicked.connect(lambda: open_update_dialog(self))
            controls.addWidget(update_button)
        controls.addStretch()
        close_btn = QPushButton("退出")
        close_btn.setObjectName("Ghost")
        close_btn.setAutoDefault(False)
        close_btn.clicked.connect(self.reject)
        controls.addWidget(close_btn)
        layout.addLayout(controls)
        shell.addWidget(form, 1)
        self.login_email.setFocus()

    def _set_theme(self, mode: str) -> None:
        self.session.config.theme = mode
        apply_theme(QApplication.instance(), mode)
        try:
            self.session.config.save()
        except OSError:
            self.status.setText("主题已切换，设置无法保存。")

    def _build_login_tab(self) -> QWidget:
        page = QWidget()
        layout = QFormLayout(page)
        layout.setSpacing(10)
        self.login_email = QLineEdit()
        self.login_email.setPlaceholderText("you@example.com")
        self.login_password = QLineEdit()
        self.login_password.setEchoMode(QLineEdit.Password)
        layout.addRow("邮箱", self.login_email)
        layout.addRow("密码", self.login_password)
        button = QPushButton("登录")
        button.clicked.connect(self._do_login)
        layout.addRow("", button)
        return page

    def _build_register_tab(self) -> QWidget:
        page = QWidget()
        layout = QFormLayout(page)
        layout.setSpacing(10)
        self.reg_email = QLineEdit()
        self.reg_email.setPlaceholderText("you@example.com")
        self.reg_name = QLineEdit()
        self.reg_name.setPlaceholderText("显示名（可选）")
        self.reg_password = QLineEdit()
        self.reg_password.setEchoMode(QLineEdit.Password)
        self.reg_password2 = QLineEdit()
        self.reg_password2.setEchoMode(QLineEdit.Password)
        self.reg_code = QLineEdit()
        self.reg_code.setMaxLength(6)
        send_code = QPushButton("发送邮箱验证码")
        send_code.clicked.connect(self._send_registration_code)
        layout.addRow("邮箱", self.reg_email)
        layout.addRow("", send_code)
        layout.addRow("邮箱验证码", self.reg_code)
        layout.addRow("显示名", self.reg_name)
        layout.addRow("密码", self.reg_password)
        layout.addRow("确认密码", self.reg_password2)
        button = QPushButton("注册并登录")
        button.clicked.connect(self._do_register)
        layout.addRow("", button)
        return page

    def _apply_server(self) -> None:
        base = self.server_edit.text().strip()
        if base:
            self.session.config.api_base = base
            self.session.api.base_url = base.rstrip("/")
            self.session.config.save()

    def _do_login(self) -> None:
        self._apply_server()
        try:
            self.session.login(self.login_email.text().strip(), self.login_password.text())
        except ApiError as exc:
            self.status.setText("登录失败：" + exc.message)
            return
        except Exception as exc:  # pragma: no cover - unexpected
            self.status.setText("登录异常：" + str(exc))
            return
        self.accept()

    def _send_registration_code(self) -> None:
        self._apply_server()
        try:
            self.session.api.send_registration_code(self.reg_email.text().strip())
        except ApiError as exc:
            self.status.setText(exc.message)
            return
        self.reg_code.clear()
        self.status.setText("若该邮箱可注册，你将收到验证码。请在 10 分钟内填写。")

    def _do_register(self) -> None:
        self._apply_server()
        if self.reg_password.text() != self.reg_password2.text():
            self.status.setText("两次密码不一致")
            return
        try:
            self.session.register(
                self.reg_email.text().strip(), self.reg_password.text(),
                self.reg_name.text().strip(), email_code=self.reg_code.text().strip(),
            )
        except ApiError as exc:
            self.status.setText("注册失败：" + exc.message)
            return
        except Exception as exc:  # pragma: no cover
            self.status.setText("注册异常：" + str(exc))
            return
        self.accept()
