"""内置 Processing 插件集合。"""

from __future__ import annotations

from ..plugin import ProcessingPlugin
from .quality import QUALITY_SUMMARY_SCHEMA, QualityPlugin

__all__ = ["QUALITY_SUMMARY_SCHEMA", "QualityPlugin", "builtin_plugins"]


def builtin_plugins() -> list[ProcessingPlugin]:
    """返回内置插件实例（后续在此追加 allan/calibration 等）。"""
    return [QualityPlugin()]
