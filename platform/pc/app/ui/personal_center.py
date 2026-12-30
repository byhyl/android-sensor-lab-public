"""Personal center: account, entitlement, devices."""

from __future__ import annotations

from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (
    QDialog,
    QFormLayout,
    QFrame,
    QLineEdit,
    QGridLayout,
    QHBoxLayout,
    QLabel,
    QMessageBox,
    QPushButton,
    QTableWidget,
    QTableWidgetItem,
    QVBoxLayout,
    QWidget,
)

from ..api import ApiError
from ..session import Session


def card() -> QFrame:
    frame = QFrame()
    frame.setObjectName("Card")
    return frame


class PersonalCenterWidget(QWidget):
    logoutRequested = Signal()

    def __init__(self, session: Session, parent=None):
        super().__init__(parent)
        self.session = session
        self._build()
        self.refresh(load_remote=False)

    def _build(self) -> None:
        root = QVBoxLayout(self)
        root.setContentsMargins(4, 4, 4, 4)
        root.setSpacing(14)

        header = QVBoxLayout()
        eyebrow = QLabel("PERSONAL CENTER")
        eyebrow.setObjectName("Eyebrow")
        title = QLabel("个人中心")
        title.setObjectName("Title")
        subtitle = QLabel("账号、授权与设备（PC 与 Android 共用同一账号）")
        subtitle.setObjectName("Subtitle")
        header.addWidget(eyebrow)
        header.addWidget(title)
        header.addWidget(subtitle)
        root.addLayout(header)

        info_card = card()
        info_layout = QGridLayout(info_card)
        info_layout.setContentsMargins(18, 16, 18, 16)
        self.email_label = QLabel("--")
        self.email_label.setObjectName("Stat")
        self.name_label = QLabel("--")
        self.name_label.setObjectName("Subtitle")
        self.role_badge = QLabel("--")
        self.role_badge.setObjectName("Badge")
        info_layout.addWidget(QLabel("账号"), 0, 0)
        info_layout.addWidget(QLabel("显示名"), 0, 1)
        info_layout.addWidget(QLabel("角色"), 0, 2)
        info_layout.addWidget(self.email_label, 1, 0)
        info_layout.addWidget(self.name_label, 1, 1)
        info_layout.addWidget(self.role_badge, 1, 2, Qt.AlignLeft)
        root.addWidget(info_card)

        ent_card = card()
        ent_layout = QGridLayout(ent_card)
        ent_layout.setContentsMargins(18, 16, 18, 16)
        self.plan_label = QLabel("--")
        self.plan_label.setObjectName("Stat")
        self.features_label = QLabel("--")
        self.features_label.setWordWrap(True)
        self.expiry_label = QLabel("--")
        self.expiry_label.setObjectName("Subtitle")
        btn_col = QVBoxLayout()
        self.validate_btn = QPushButton("在线校验授权")
        self.validate_btn.clicked.connect(self._validate)
        refresh_btn = QPushButton("刷新资料")
        refresh_btn.setObjectName("Ghost")
        refresh_btn.clicked.connect(lambda: self.refresh(load_remote=True))
        password_btn = QPushButton("修改密码")
        password_btn.setObjectName("Ghost")
        password_btn.clicked.connect(self._change_password)
        btn_col.addWidget(self.validate_btn)
        btn_col.addWidget(refresh_btn)
        btn_col.addWidget(password_btn)
        ent_layout.addWidget(QLabel("套餐"), 0, 0)
        ent_layout.addWidget(QLabel("功能"), 0, 1)
        ent_layout.addWidget(QLabel("到期"), 0, 2)
        ent_layout.addWidget(self.plan_label, 1, 0)
        ent_layout.addWidget(self.features_label, 1, 1)
        ent_layout.addWidget(self.expiry_label, 1, 2)
        ent_layout.addLayout(btn_col, 0, 3, 2, 1)
        root.addWidget(ent_card)

        dev_card = card()
        dev_layout = QVBoxLayout(dev_card)
        dev_layout.setContentsMargins(18, 16, 18, 16)
        dev_layout.addWidget(QLabel("已绑定设备"))
        self.device_table = QTableWidget(0, 4)
        self.device_table.setHorizontalHeaderLabels(["名称", "平台", "最近使用", "状态"])
        self.device_table.horizontalHeader().setStretchLastSection(True)
        self.device_table.verticalHeader().setVisible(False)
        self.device_table.setMinimumHeight(150)
        dev_layout.addWidget(self.device_table)
        root.addWidget(dev_card)

        bottom = QHBoxLayout()
        self.status_label = QLabel("")
        self.status_label.setObjectName("Subtitle")
        bottom.addWidget(self.status_label, 1)
        logout_btn = QPushButton("退出登录")
        logout_btn.setObjectName("Ghost")
        logout_btn.clicked.connect(self._logout)
        bottom.addWidget(logout_btn)
        root.addLayout(bottom)
        root.addStretch(1)

    def refresh(self, load_remote: bool = True, data: dict | None = None) -> None:
        if data is None and load_remote:
            try:
                data = self.session.me()
            except ApiError as exc:
                self.status_label.setText("资料刷新失败：" + exc.message)
                data = None
        user = (data or {}).get("user") or self.session.user or {}
        entitlement = (data or {}).get("entitlement") or {}
        devices = (data or {}).get("devices") or []
        self.email_label.setText(str(user.get("email") or "--"))
        self.name_label.setText(str(user.get("display_name") or "--"))
        self.role_badge.setText("管理员" if user.get("role") == "admin" else "用户")
        licensed = bool(entitlement.get("licensed"))
        self.plan_label.setText(str(entitlement.get("plan") or "未授权"))
        self.plan_label.setObjectName("Stat")
        self.features_label.setText("、".join(entitlement.get("features") or []) or "--")
        self.expiry_label.setText(str(entitlement.get("expires_at") or ("长期" if licensed else "—")))
        if not licensed:
            self.status_label.setText("账号尚未获得授权：请联系管理员开通（无自助购买）")
        self._fill_devices(devices)

    def _fill_devices(self, devices: list) -> None:
        self.device_table.setRowCount(0)
        for device in devices:
            row = self.device_table.rowCount()
            self.device_table.insertRow(row)
            self.device_table.setItem(row, 0, QTableWidgetItem(str(device.get("name") or "--")))
            self.device_table.setItem(row, 1, QTableWidgetItem(str(device.get("platform") or "--")))
            self.device_table.setItem(row, 2, QTableWidgetItem(str(device.get("last_seen_at") or "--")))
            self.device_table.setItem(row, 3, QTableWidgetItem("已解绑" if device.get("revoked") else "生效中"))

    def _validate(self) -> None:
        try:
            response = self.session.validate_license()
        except ApiError as exc:
            QMessageBox.warning(self, "授权校验失败", exc.message)
            return
        payload = self.session.entitlement_payload
        if payload:
            QMessageBox.information(
                self,
                "授权校验成功",
                "套餐：" + str(payload.get("plan") or response.get("plan")) + "\n功能：" + "、".join(payload.get("features") or []) + "\n到期：" + str(payload.get("exp") and __import__("datetime").datetime.fromtimestamp(payload["exp"]).strftime("%Y-%m-%d %H:%M")) ,
            )
        else:
            QMessageBox.information(self, "授权校验成功", "已获取授权令牌")
        try:
            data = self.session.me()
            self.refresh(load_remote=False, data=data)
        except ApiError:
            pass

    def _change_password(self) -> None:
        dialog = ChangePasswordDialog(self)
        if dialog.exec() != QDialog.Accepted:
            return
        try:
            self.session.change_password(dialog.old_password, dialog.new_password)
        except ApiError as exc:
            QMessageBox.warning(self, "修改密码失败", exc.message)
            return
        QMessageBox.information(self, "修改成功", "密码已修改，所有会话已失效，请重新登录。")
        self.logoutRequested.emit()

    def _logout(self) -> None:
        self.session.logout()
        self.logoutRequested.emit()


class ChangePasswordDialog(QDialog):
    def __init__(self, parent=None):
        super().__init__(parent)
        self.setWindowTitle("修改密码")
        self.setMinimumWidth(380)
        self.old_password = ""
        self.new_password = ""
        layout = QVBoxLayout(self)
        layout.setContentsMargins(22, 18, 22, 18)
        form = QFormLayout()
        self.old_edit = QLineEdit()
        self.old_edit.setEchoMode(QLineEdit.Password)
        self.new_edit = QLineEdit()
        self.new_edit.setEchoMode(QLineEdit.Password)
        self.confirm_edit = QLineEdit()
        self.confirm_edit.setEchoMode(QLineEdit.Password)
        form.addRow("当前密码", self.old_edit)
        form.addRow("新密码（至少 8 位）", self.new_edit)
        form.addRow("确认新密码", self.confirm_edit)
        layout.addLayout(form)
        self.error_label = QLabel("")
        self.error_label.setObjectName("BadgeBad")
        layout.addWidget(self.error_label)
        buttons = QHBoxLayout()
        cancel = QPushButton("取消")
        cancel.setObjectName("Ghost")
        cancel.clicked.connect(self.reject)
        submit = QPushButton("确认修改")
        submit.clicked.connect(self._submit)
        buttons.addWidget(cancel)
        buttons.addWidget(submit)
        layout.addLayout(buttons)

    def _submit(self) -> None:
        old = self.old_edit.text()
        new = self.new_edit.text()
        if len(new) < 8:
            self.error_label.setText("新密码至少 8 位")
            return
        if new != self.confirm_edit.text():
            self.error_label.setText("两次输入的新密码不一致")
            return
        if old == new:
            self.error_label.setText("新密码不能与当前密码相同")
            return
        self.old_password = old
        self.new_password = new
        self.accept()
