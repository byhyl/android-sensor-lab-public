"""Processing 插件契约与注册表（P0 基础设施，不实现具体算法）。"""

from .plugin import BaseProcessingPlugin, PluginRegistry, PluginRegistryError, ProcessingPlugin

__all__ = [
    "BaseProcessingPlugin",
    "PluginRegistry",
    "PluginRegistryError",
    "ProcessingPlugin",
]
