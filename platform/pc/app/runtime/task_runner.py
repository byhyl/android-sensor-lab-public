"""Qt 任务运行器：把 ProcessingPlugin / TaskBase 接入 RunStore + RunContext。

UI 线程只负责提交任务与接收信号；真正的处理逻辑跑在 QThreadPool 的 QRunnable 中。
每次运行自动完成：

1. RunStore.create() 建立 runs/<run_id>/ 与初始 run.json；
2. 构造 RunContext（run.log、progress 回调、取消检查）；
3. 调用插件/任务的 run()；
4. RunStore.finish() 落盘状态、输出哈希；
5. 通过 Qt 信号转发 started / progress / finished / failed / cancelled。

同步模式（run_plugin_sync / run_task_sync）走同一套流程但不经过线程池，供 pytest
或命令行复用。UI 关闭时 shutdown() 只请求取消并抑制后续信号，避免工作线程回调
已销毁窗口。
"""

from __future__ import annotations

import logging
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import TYPE_CHECKING, Any, Callable, Mapping

from PySide6.QtCore import QObject, QRunnable, QThreadPool, Signal

from ..core.tasks import (
    RunContext,
    TaskBase,
    TaskCancelled,
    TaskResult,
)
from ..projects import DatasetRecord
from ..workspace.runs import RunRecord, RunStore

if TYPE_CHECKING:
    from ..processing.plugin import ProcessingPlugin

__all__ = ["TaskRunner"]

_logger = logging.getLogger("sensorlab.runtime")


@dataclass
class _ActiveRun:
    record: RunRecord
    context: RunContext
    cancel_event: threading.Event


class _WorkRunnable(QRunnable):
    """线程池中执行一次插件/任务调用。"""

    def __init__(self, runner: "TaskRunner", active: _ActiveRun, work: Callable[[RunContext], TaskResult]) -> None:
        super().__init__()
        self._runner = runner
        self._active = active
        self._work = work
        self.setAutoDelete(True)

    def run(self) -> None:
        self._runner._execute_and_emit(self._active, self._work)


class TaskRunner(QObject):
    """把插件/任务包装为可取消的 Qt 后台运行。"""

    started = Signal(str)
    progress = Signal(str, float, str)
    finished = Signal(str, object)
    failed = Signal(str, str)
    cancelled = Signal(str)

    def __init__(self, run_store: RunStore, max_threads: int = 2, parent: QObject | None = None) -> None:
        super().__init__(parent)
        self._store = run_store
        self._max_threads = max(1, int(max_threads))
        self._pool: QThreadPool | None = None
        self._active: dict[str, _ActiveRun] = {}
        self._lock = threading.RLock()
        self._closing = False

    # -- 提交 -------------------------------------------------------------
    def submit_plugin(
        self,
        plugin: "ProcessingPlugin",
        dataset: DatasetRecord,
        params: Mapping[str, Any] | None = None,
        *,
        extra_tool_versions: Mapping[str, str] | None = None,
    ) -> str:
        """异步执行插件，返回 run_id；进度/结果通过信号转发。"""
        resolved = dict(params) if params is not None else dict(plugin.default_params())
        return self.submit(
            plugin_id=str(plugin.plugin_id),
            plugin_name=str(getattr(plugin, "name", "")),
            plugin_version=str(getattr(plugin, "version", "")),
            dataset=dataset,
            params=resolved,
            extra_tool_versions=extra_tool_versions,
            work=lambda ctx: plugin.run(ctx, dataset, resolved),
        )

    def submit_task(
        self,
        task: TaskBase,
        dataset: DatasetRecord | None = None,
        params: Mapping[str, Any] | None = None,
        *,
        plugin_id: str = "",
        extra_tool_versions: Mapping[str, str] | None = None,
    ) -> str:
        """异步执行 TaskBase，返回 run_id。"""
        task_id = plugin_id or str(getattr(task, "task_id", "") or type(task).__name__)
        task_name = str(getattr(task, "name", "") or task_id)
        resolved = dict(params or {})
        return self.submit(
            plugin_id=task_id,
            plugin_name=task_name,
            plugin_version=str(getattr(task, "version", "")),
            dataset=dataset,
            params=resolved,
            extra_tool_versions=extra_tool_versions,
            work=lambda ctx: task.execute(ctx),
        )

    def submit(
        self,
        *,
        plugin_id: str,
        work: Callable[[RunContext], TaskResult],
        dataset: DatasetRecord | None = None,
        params: Mapping[str, Any] | None = None,
        plugin_name: str = "",
        plugin_version: str = "",
        extra_tool_versions: Mapping[str, str] | None = None,
    ) -> str:
        """通用提交入口：自动创建 run + RunContext，在线程池中执行 work。"""
        if self._closing:
            raise RuntimeError("任务运行器已关闭")
        record = self._create_run(plugin_id, plugin_name, plugin_version, params, dataset, extra_tool_versions)
        active = self._prepare(record)
        with self._lock:
            self._active[record.run_id] = active
        try:
            self._ensure_pool().start(_WorkRunnable(self, active, work))
        except Exception:
            with self._lock:
                self._active.pop(record.run_id, None)
            active.context.close()
            self._store.finish(active.record, "failed", error="线程池启动失败")
            raise
        self._emit_started(record.run_id)
        return record.run_id

    # -- 同步模式（测试/CLI） --------------------------------------------
    def run_plugin_sync(
        self,
        plugin: "ProcessingPlugin",
        dataset: DatasetRecord,
        params: Mapping[str, Any] | None = None,
        *,
        extra_tool_versions: Mapping[str, str] | None = None,
    ) -> tuple[RunRecord, TaskResult]:
        """同步执行插件（不经过线程池），返回 (已完成的 run 记录, TaskResult)。"""
        resolved = dict(params) if params is not None else dict(plugin.default_params())
        return self._run_sync(
            plugin_id=str(plugin.plugin_id),
            plugin_name=str(getattr(plugin, "name", "")),
            plugin_version=str(getattr(plugin, "version", "")),
            dataset=dataset,
            params=resolved,
            extra_tool_versions=extra_tool_versions,
            work=lambda ctx: plugin.run(ctx, dataset, resolved),
        )

    def run_task_sync(
        self,
        task: TaskBase,
        dataset: DatasetRecord | None = None,
        params: Mapping[str, Any] | None = None,
        *,
        plugin_id: str = "",
        extra_tool_versions: Mapping[str, str] | None = None,
    ) -> tuple[RunRecord, TaskResult]:
        task_id = plugin_id or str(getattr(task, "task_id", "") or type(task).__name__)
        task_name = str(getattr(task, "name", "") or task_id)
        return self._run_sync(
            plugin_id=task_id,
            plugin_name=task_name,
            plugin_version=str(getattr(task, "version", "")),
            dataset=dataset,
            params=dict(params or {}),
            extra_tool_versions=extra_tool_versions,
            work=lambda ctx: task.execute(ctx),
        )

    # -- 取消/关闭 --------------------------------------------------------
    def cancel(self, run_id: str) -> bool:
        """请求取消一个运行；返回该 run 是否仍处于活动状态。"""
        with self._lock:
            active = self._active.get(run_id)
        if active is None:
            return False
        active.cancel_event.set()
        try:
            active.context.request_cancel()
        except Exception:
            _logger.exception("取消运行失败：%s", run_id)
        return True

    def cancel_all(self) -> int:
        requested = 0
        for run_id in self.active_run_ids():
            if self.cancel(run_id):
                requested += 1
        return requested

    def active_run_ids(self) -> list[str]:
        with self._lock:
            return sorted(self._active)

    def is_running(self, run_id: str) -> bool:
        with self._lock:
            return run_id in self._active

    def shutdown(self, wait_ms: int = 0) -> None:
        """UI 关闭时调用：抑制后续信号并请求取消所有运行。"""
        self._closing = True
        self.cancel_all()
        pool = self._pool
        if pool is not None and wait_ms > 0:
            try:
                pool.waitForDone(int(wait_ms))
            except Exception:
                _logger.exception("等待线程池退出失败")

    # -- 内部 -------------------------------------------------------------
    def _create_run(
        self,
        plugin_id: str,
        plugin_name: str,
        plugin_version: str,
        params: Mapping[str, Any] | None,
        dataset: DatasetRecord | None,
        extra_tool_versions: Mapping[str, str] | None,
    ) -> RunRecord:
        return self._store.create(
            plugin_id,
            plugin_name=plugin_name,
            plugin_version=plugin_version,
            params=params,
            dataset=dataset,
            tool_versions=extra_tool_versions,
        )

    def _prepare(self, record: RunRecord) -> _ActiveRun:
        cancel_event = threading.Event()
        context = RunContext(
            record.run_id,
            Path(record.path),
            progress=lambda percent, message: self._emit_progress(record.run_id, percent, message),
            cancel=cancel_event.is_set,
        )
        return _ActiveRun(record=record, context=context, cancel_event=cancel_event)

    def _run_sync(
        self,
        *,
        plugin_id: str,
        plugin_name: str,
        plugin_version: str,
        dataset: DatasetRecord | None,
        params: Mapping[str, Any] | None,
        extra_tool_versions: Mapping[str, str] | None,
        work: Callable[[RunContext], TaskResult],
    ) -> tuple[RunRecord, TaskResult]:
        if self._closing:
            raise RuntimeError("任务运行器已关闭")
        record = self._create_run(plugin_id, plugin_name, plugin_version, params, dataset, extra_tool_versions)
        active = self._prepare(record)
        self._emit_started(record.run_id)
        result = self._execute(active, work)
        self._emit_result(record.run_id, result)
        return active.record, result

    def _execute(self, active: _ActiveRun, work: Callable[[RunContext], TaskResult]) -> TaskResult:
        try:
            result = work(active.context)
            if not isinstance(result, TaskResult):
                result = TaskResult.failure("插件必须返回 TaskResult，实际为 %r" % (type(result),))
        except TaskCancelled as exc:
            result = TaskResult.cancelled(str(exc))
        except Exception as exc:  # noqa: BLE001 - 失败归档为 run 状态，不能抛回线程池
            active.context.logger.exception("运行失败：%s", active.record.run_id)
            result = TaskResult.failure(str(exc))
        finally:
            active.context.close()
        try:
            self._store.finish(active.record, result.status, error=result.error)
        except Exception:
            _logger.exception("写入 run.json 失败：%s", active.record.run_id)
        return result

    def _execute_and_emit(self, active: _ActiveRun, work: Callable[[RunContext], TaskResult]) -> None:
        result = self._execute(active, work)
        with self._lock:
            self._active.pop(active.record.run_id, None)
        self._emit_result(active.record.run_id, result)

    def _emit_started(self, run_id: str) -> None:
        if not self._closing:
            self.started.emit(run_id)

    def _emit_progress(self, run_id: str, percent: float, message: str) -> None:
        if not self._closing:
            self.progress.emit(run_id, float(percent), str(message))

    def _emit_result(self, run_id: str, result: TaskResult) -> None:
        if self._closing:
            return
        if result.status == "succeeded":
            self.finished.emit(run_id, result)
        elif result.status == "cancelled":
            self.cancelled.emit(run_id)
        else:
            self.failed.emit(run_id, result.error or result.message or "运行失败")

    def _ensure_pool(self) -> QThreadPool:
        if self._pool is None:
            self._pool = QThreadPool()
            self._pool.setMaxThreadCount(self._max_threads)
        return self._pool
