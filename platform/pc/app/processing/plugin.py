"""Processing 插件契约与注册表。

设计参考 docs/FRAMEWORK_REFERENCE.md 3.3 节（napari/QCoDeS 风格）：

* ProcessingPlugin 声明元数据、输入/输出类型、默认参数、校验与执行；
* 插件不直接创建 QWidget，UI 由主程序按插件声明动态渲染；
* PluginRegistry 按 plugin_id 管理插件，重复 ID 拒绝。

本模块只依赖 pc/app/core/tasks.py 与 pc/app/projects.py，不依赖 Qt。
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Any, Protocol, runtime_checkable

from ..core.tasks import RunContext, TaskResult
from ..projects import DatasetRecord

__all__ = [
    "BaseProcessingPlugin",
    "PluginRegistry",
    "PluginRegistryError",
    "ProcessingPlugin",
]


@runtime_checkable
class ProcessingPlugin(Protocol):
    """处理插件的最小契约。

    元数据：
        plugin_id: 全局唯一 ID（如 "builtin.quality"）。
        name: 展示名。
        version: 插件语义化版本，与主程序解耦。
        input_kinds: 可接受的数据集类型，如 {"session", "calibration"}。
        output_kinds: 产出类型，如 {"quality", "report"}。

    方法：
        default_params(): 默认参数（可 JSON 序列化）。
        validate(dataset, params): 返回错误文本列表；空列表表示可执行。
        run(ctx, dataset, params): 执行并返回 TaskResult，输出写入 run 目录。
    """

    plugin_id: str
    name: str
    version: str
    input_kinds: set[str] | frozenset[str]
    output_kinds: set[str] | frozenset[str]

    def default_params(self) -> dict[str, Any]: ...

    def validate(self, dataset: DatasetRecord | None, params: dict[str, Any]) -> list[str]: ...

    def run(self, ctx: RunContext, dataset: DatasetRecord, params: dict[str, Any]) -> TaskResult: ...


class BaseProcessingPlugin(ABC):
    """插件抽象基类：提供默认元数据与通用校验，子类实现 run()。"""

    plugin_id: str = ""
    name: str = ""
    version: str = "0.1.0"
    input_kinds: set[str] | frozenset[str] = frozenset()
    output_kinds: set[str] | frozenset[str] = frozenset()

    def default_params(self) -> dict[str, Any]:
        return {}

    def validate(self, dataset: DatasetRecord | None, params: dict[str, Any]) -> list[str]:
        errors: list[str] = []
        if dataset is None:
            errors.append("缺少输入数据集")
        if not isinstance(params, dict):
            errors.append("参数必须是字典")
        return errors

    @abstractmethod
    def run(self, ctx: RunContext, dataset: DatasetRecord, params: dict[str, Any]) -> TaskResult:
        """执行处理；循环中应调用 ctx.check_cancelled() 并可用 ctx.report_progress()。"""


class PluginRegistryError(ValueError):
    """插件注册/契约错误。"""


class PluginRegistry:
    """按 plugin_id 管理处理插件；重复 ID 拒绝。"""

    def __init__(self) -> None:
        self._plugins: dict[str, ProcessingPlugin] = {}

    def register(self, plugin: ProcessingPlugin) -> ProcessingPlugin:
        """注册插件并返回它；ID 为空/重复/缺少方法时抛 PluginRegistryError。"""
        plugin_id = str(getattr(plugin, "plugin_id", "") or "").strip()
        if not plugin_id:
            raise PluginRegistryError("插件缺少 plugin_id")
        if plugin_id in self._plugins:
            raise PluginRegistryError("插件 ID 重复：" + plugin_id)
        for method in ("default_params", "validate", "run"):
            if not callable(getattr(plugin, method, None)):
                raise PluginRegistryError("插件 %s 缺少方法 %s" % (plugin_id, method))
        self._plugins[plugin_id] = plugin
        return plugin

    def get(self, plugin_id: str) -> ProcessingPlugin | None:
        return self._plugins.get(str(plugin_id or "").strip())

    def list(self) -> list[ProcessingPlugin]:
        return [self._plugins[key] for key in sorted(self._plugins)]

    def find_by_input(self, kind: str) -> list[ProcessingPlugin]:
        """返回能处理指定输入类型（session/calibration/...）的插件，按 ID 排序。"""
        target = str(kind or "").strip()
        if not target:
            return []
        found: list[ProcessingPlugin] = []
        for plugin in self.list():
            kinds = getattr(plugin, "input_kinds", ()) or ()
            try:
                if target in kinds:
                    found.append(plugin)
            except TypeError:
                continue
        return found

    def __len__(self) -> int:
        return len(self._plugins)

    def __contains__(self, plugin_id: object) -> bool:
        return str(plugin_id) in self._plugins

    def __iter__(self):
        return iter(self.list())
