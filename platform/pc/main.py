"""SensorLab PC client entry point (MVP shell)."""

from __future__ import annotations

import sys

from PySide6.QtWidgets import QApplication, QDialog

from .app.api import ApiError, SensorLabApi
from .app.config import AppConfig
from .app.session import Session
from .app.ui.login_dialog import LoginDialog
from .app.ui.main_window import MainWindow
from .app.ui.theme import apply_theme


def _ensure_session(session: Session) -> bool:
    if session.access_token:
        try:
            session.me()
            return True
        except ApiError:
            if session.refresh_token and session.refresh():
                try:
                    session.me()
                    return True
                except ApiError:
                    pass
            session.clear()
    dialog = LoginDialog(session)
    return dialog.exec() == QDialog.Accepted


def main() -> int:
    app = QApplication(sys.argv)
    app.setApplicationName("SensorLab PC")
    config = AppConfig.load()
    apply_theme(app, config.theme)
    api = SensorLabApi(config.api_base)
    session = Session(api=api, config=config)
    session.restore()

    if not _ensure_session(session):
        return 0

    window = MainWindow(session)
    window.logoutRequested.connect(lambda: _relogin(window, session))
    window.show()
    return app.exec()


def _relogin(window: MainWindow, session: Session) -> None:
    window.close()
    if not _ensure_session(session):
        QApplication.instance().quit()
        return
    new_window = MainWindow(session)
    new_window.logoutRequested.connect(lambda: _relogin(new_window, session))
    new_window.show()


if __name__ == "__main__":
    raise SystemExit(main())
