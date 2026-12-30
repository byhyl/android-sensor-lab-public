"""Light and dark palettes for the desktop workbench."""

from __future__ import annotations

from PySide6.QtGui import QColor, QPalette
from PySide6.QtWidgets import QApplication

THEMES = {
    "light": dict(bg="#f5f7fb", panel="#ffffff", rail="#f8faff", raised="#edf2fa", line="#dbe3ef",
                  text="#19253b", muted="#52647d", accent="#2457d6", hover="#1947b9",
                  soft="#e8efff", select="#204cae", ink="#ffffff", map="#eaf1fc", grid="#d3e0f3"),
    "dark": dict(bg="#151923", panel="#1c2330", rail="#191e29", raised="#242e3f", line="#303e54",
                 text="#edf3ff", muted="#abbad0", accent="#80a9ff", hover="#a6c2ff",
                 soft="#253753", select="#cadbff", ink="#101b30", map="#1c2b44", grid="#304361"),
}

QSS = """
QWidget { color: %(text)s; font-family: "Microsoft YaHei UI", "Segoe UI", "Noto Sans CJK SC"; font-size: 13px; }
QMainWindow, QDialog, QWidget#Canvas { background: %(bg)s; }
QWidget#Sidebar { background: %(rail)s; border-right: 1px solid %(line)s; }
QFrame#Card, QFrame#FormCard { background: %(panel)s; border: 1px solid %(line)s; border-radius: 14px; }
QFrame#Hero { background: %(map)s; border: 1px solid %(line)s; border-radius: 16px; }
QLabel#Title { font-size: 27px; font-weight: 700; }
QLabel#SectionTitle { font-size: 17px; font-weight: 650; }
QLabel#Brand { font-size: 16px; font-weight: 750; }
QLabel#BrandMark { font-size: 16px; font-weight: 750; color: %(ink)s; background: %(accent)s; border-radius: 10px; }
QLabel#Subtitle, QLabel#Eyebrow { color: %(muted)s; font-size: 12px; }
QLabel#Stat { font-size: 25px; font-weight: 700; }
QLabel#Badge, QLabel#BadgeBad { background: %(soft)s; color: %(select)s; border-radius: 7px; padding: 4px 8px; }
QPushButton {
    background: %(accent)s; color: %(ink)s; border: 1px solid %(accent)s;
    border-radius: 8px; padding: 7px 13px; font-weight: 600; min-height: 18px;
}
QPushButton:hover { background: %(hover)s; border-color: %(hover)s; }
QPushButton:disabled { background: %(raised)s; color: %(muted)s; border-color: %(line)s; }
QPushButton#Ghost { background: %(panel)s; color: %(text)s; border: 1px solid %(line)s; }
QPushButton#Ghost:hover { background: %(soft)s; color: %(select)s; border-color: %(accent)s; }
QPushButton#Ghost:disabled { background: %(raised)s; color: %(muted)s; }
QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox, QPlainTextEdit {
    background: %(panel)s; border: 1px solid %(line)s; border-radius: 8px;
    padding: 7px 9px; selection-background-color: %(soft)s; selection-color: %(select)s;
}
QLineEdit:focus, QComboBox:focus, QSpinBox:focus, QDoubleSpinBox:focus, QPushButton:focus { border-color: %(accent)s; }
QComboBox::drop-down { width: 22px; border: none; background: transparent; }
QComboBox QAbstractItemView { background: %(panel)s; selection-background-color: %(soft)s; selection-color: %(select)s; }
QProgressBar { background: %(raised)s; border: 1px solid %(line)s; border-radius: 7px; text-align: center; color: %(text)s; }
QProgressBar::chunk { background: %(accent)s; border-radius: 6px; }
QTabWidget::pane { border: 1px solid %(line)s; border-radius: 9px; }
QTabWidget#AuthTabs::pane { border: none; padding-top: 5px; }
QTabBar::tab { color: %(muted)s; padding: 8px 14px; border-bottom: 2px solid transparent; }
QTabBar::tab:selected { color: %(select)s; border-color: %(accent)s; font-weight: 600; }
QListWidget { background: transparent; border: none; outline: none; }
QListWidget::item { color: %(muted)s; padding: 9px 11px; border-radius: 8px; margin: 2px 0; }
QListWidget::item:hover { background: %(raised)s; }
QListWidget::item:selected { background: %(soft)s; color: %(select)s; }
QTableWidget { background: %(panel)s; alternate-background-color: %(rail)s; border: 1px solid %(line)s;
    border-radius: 8px; gridline-color: %(line)s; selection-background-color: %(soft)s; selection-color: %(select)s; }
QHeaderView::section { background: %(raised)s; color: %(muted)s; border: none; padding: 7px; }
QStatusBar { color: %(muted)s; }
QToolTip { background: %(panel)s; color: %(text)s; border: 1px solid %(line)s; padding: 4px; }
"""


def colors(widget) -> dict[str, str]:
    return THEMES.get(widget.window().property("sensorlabTheme") or QApplication.instance().property("sensorlabTheme"), THEMES["light"])


def apply_theme(app: QApplication, mode: str = "light") -> None:
    theme = THEMES.get(mode, THEMES["light"])
    app.setProperty("sensorlabTheme", mode)
    app.setStyle("Fusion")
    palette = QPalette()
    for role, value in {
        QPalette.Window: theme["bg"], QPalette.WindowText: theme["text"],
        QPalette.Base: theme["panel"], QPalette.AlternateBase: theme["rail"],
        QPalette.Text: theme["text"], QPalette.PlaceholderText: theme["muted"],
        QPalette.Button: theme["panel"], QPalette.ButtonText: theme["text"],
        QPalette.Highlight: theme["soft"], QPalette.HighlightedText: theme["select"],
        QPalette.ToolTipBase: theme["panel"], QPalette.ToolTipText: theme["text"],
    }.items():
        palette.setColor(role, QColor(value))
    app.setPalette(palette)
    app.setStyleSheet(QSS % theme)
