"""Headless UI smoke test (QT_QPA_PLATFORM=offscreen)."""

from __future__ import annotations

import os
import sys
from pathlib import Path

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from PySide6.QtWidgets import QApplication  # noqa: E402

from pc.app.api import SensorLabApi  # noqa: E402
from pc.app.config import AppConfig  # noqa: E402
from pc.app.session import Session  # noqa: E402
from pc.app.ui.login_dialog import LoginDialog  # noqa: E402
from pc.app.ui.main_window import MainWindow  # noqa: E402
from pc.app.ui.theme import apply_theme  # noqa: E402
from sensorlab_pc_entry import main as packaged_entry  # noqa: E402


def main() -> int:
    assert callable(packaged_entry)
    app = QApplication([])
    apply_theme(app)
    config = AppConfig(api_base="http://127.0.0.1:9")
    session = Session(api=SensorLabApi(config.api_base), config=config)
    session.user = {"email": "smoke@test.local", "display_name": "Smoke", "role": "user"}
    dialog = LoginDialog(session)
    dialog.show()
    window = MainWindow(session, load_remote=False)
    window.show()
    app.processEvents()
    for row in range(window.nav.count()):
        window.nav.setCurrentRow(row)
        app.processEvents()
    print("UI smoke OK:", dialog.windowTitle(), "|", window.windowTitle())
    print("UI nav OK:", window.nav.count(), "pages")
    window.close()
    dialog.close()
    app.processEvents()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
