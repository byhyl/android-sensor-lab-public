"""任务与运行上下文基础设施（纯 Python，不依赖 Qt）。

后续 Processing 插件统一通过这里的对象执行：

* RunContext：运行目录、日志、进度回调与取消检查；
* Task / TaskBase：可执行任务的统一形状；
* TaskResult：任务的序列化友好结果。

本模块只依赖标准库，可在 UI 线程之外（QThreadPool、CLI、pytest）复用。
"""

from __future__ import annotations

import logging
import threading
import time
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Protocol, Sequence, runtime_checkable

__all__ = [
    "STATUSES",
    "STATUS_CANCELLED",
    "STATUS_FAILED",
    "STATUS_SUCCEEDED",
    "CancelCallback",
    "ProgressCallback",
    "RunContext",
    "Task",
    "TaskBase",
    "TaskCancelled",
    "TaskResult",
]

STATUS_SUCCEEDED = "succeeded"
STATUS_FAILED = "failed"
STATUS_CANCELLED = "cancelled"
STATUSES = frozenset({STATUS_SUCCEEDED, STATUS_FAILED, STATUS_CANCELLED})

# 进度回调签名：(0-100 的百分比, 状态文本)
ProgressCallback = Callable[[float, str], None]
# 取消检查回调：返回 True 表示已请求取消（可接 UI 的取消按钮状态）
CancelCallback = Callable[[], bool]


class TaskCancelled(RuntimeError):
    """任务在检查点发现取消请求时抛出；TaskBase.execute 会把它转成 cancelled 结果。"""


def _create_file_logger(run_id: str, log_path: Path) -> tuple[logging.Logger, logging.Handler | None]:
    """为一次运行创建独立 logger，日志写入 run_dir/run.log。"""
    logger = logging.getLogger("sensorlab.run." + str(run_id))
    logger.setLevel(logging.INFO)
    logger.propagate = False
    for handler in list(logger.handlers):
        logger.removeHandler(handler)
        try:
            handler.close()
        except Exception:
            pass
    try:
        handler = logging.FileHandler(log_path, encoding="utf-8")
    except OSError:
        logger.addHandler(logging.NullHandler())
        return logger, None
    handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(message)s"))
    logger.addHandler(handler)
    return logger, handler


class RunContext:
    """一次运行的可变上下文，传给 Task / ProcessingPlugin。

    参数：
        run_id: 运行 ID（与 workspace run 记录一致）。
        run_dir: 运行目录，日志与 outputs/ 都写在这里。
        logger: 可选外部 logger；默认自动创建写入 run_dir/run.log 的 logger。
        progress: 可选进度回调 (percent, message)。
        cancel: 可选取消检查回调；同时支持 request_cancel 内部标记。
    """

    def __init__(
        self,
        run_id: str,
        run_dir: str | Path,
        *,
        logger: logging.Logger | None = None,
        progress: ProgressCallback | None = None,
        cancel: CancelCallback | None = None,
        log_name: str = "run.log",
    ) -> None:
        text = str(run_id or "").strip()
        if not text:
            raise ValueError("run_id 不能为空")
        self.run_id = text
        self.run_dir = Path(run_dir)
        self.run_dir.mkdir(parents=True, exist_ok=True)
        self.outputs_dir = self.run_dir / "outputs"
        self.outputs_dir.mkdir(parents=True, exist_ok=True)
        self.log_path = self.run_dir / log_name
        self._progress = progress
        self._cancel_callback = cancel
        self._cancel_event = threading.Event()
        self._last_progress: tuple[float, str] | None = None
        if logger is None:
            self.logger, self._owned_handler = _create_file_logger(self.run_id, self.log_path)
        else:
            self.logger = logger
            self._owned_handler = None

    # -- 进度 -------------------------------------------------------------
    @property
    def last_progress(self) -> tuple[float, str] | None:
        return self._last_progress

    def report_progress(self, percent: float, message: str = "") -> None:
        """上报 0-100 的进度，越界值截断；无回调时仅记录最近一次进度。"""
        try:
            value = float(percent)
        except (TypeError, ValueError) as exc:
            raise ValueError("进度必须是数字：%r" % (percent,)) from exc
        value = min(100.0, max(0.0, value))
        text = str(message)
        self._last_progress = (value, text)
        if self._progress is not None:
            self._progress(value, text)

    # -- 取消 -------------------------------------------------------------
    @property
    def is_cancelled(self) -> bool:
        if self._cancel_event.is_set():
            return True
        if self._cancel_callback is None:
            return False
        try:
            return bool(self._cancel_callback())
        except Exception:
            self.logger.exception("取消检查回调执行失败，按未取消处理")
            return False

    def check_cancelled(self) -> None:
        """在任务循环中调用；已取消则抛 TaskCancelled。"""
        if self.is_cancelled:
            raise TaskCancelled("任务已取消：" + self.run_id)

    def request_cancel(self) -> None:
        if not self._cancel_event.is_set():
            self._cancel_event.set()
            self.logger.warning("收到取消请求：%s", self.run_id)

    # -- 文件与日志 -------------------------------------------------------
    def output_path(self, relative: str | Path) -> Path:
        """返回 outputs/ 下安全相对路径的绝对路径，并创建父目录。"""
        text = str(relative).replace("\\", "/")
        if not text or Path(text).is_absolute() or ":" in text or any(part == ".." for part in text.split("/")):
            raise ValueError("输出路径必须是 outputs/ 下的相对路径：%r" % (relative,))
        parts = [part for part in text.split("/") if part not in ("", ".")]
        if not parts:
            raise ValueError("输出路径不能为空：%r" % (relative,))
        path = self.outputs_dir.joinpath(*parts)
        path.parent.mkdir(parents=True, exist_ok=True)
        return path

    def relative_path(self, path: str | Path) -> str:
        """把运行目录内的路径转成相对路径；越界抛 ValueError。"""
        target = Path(path)
        if not target.is_absolute():
            target = self.run_dir / target
        try:
            return target.resolve().relative_to(self.run_dir.resolve()).as_posix()
        except ValueError as exc:
            raise ValueError("路径不在运行目录内：%s" % (path,)) from exc

    def log(self, message: str, level: int = logging.INFO) -> None:
        self.logger.log(level, message)

    # -- 生命周期 ---------------------------------------------------------
    def close(self) -> None:
        """关闭本上下文创建的日志文件句柄（外部传入的 logger 不处理）。"""
        handler = self._owned_handler
        if handler is None:
            return
        self._owned_handler = None
        try:
            handler.flush()
        except Exception:
            pass
        try:
            self.logger.removeHandler(handler)
            handler.close()
        except Exception:
            pass

    def __enter__(self) -> "RunContext":
        return self

    def __exit__(self, exc_type, exc, traceback) -> None:
        self.close()

    def __repr__(self) -> str:
        return "RunContext(run_id=%r, run_dir=%r)" % (self.run_id, str(self.run_dir))


@dataclass
class TaskResult:
    """任务执行结果；status 只允许 succeeded / failed / cancelled。"""

    status: str = STATUS_SUCCEEDED
    message: str = ""
    run_id: str = ""
    outputs: list[str] = field(default_factory=list)
    metrics: dict[str, Any] = field(default_factory=dict)
    error: str = ""
    duration_s: float = 0.0

    def __post_init__(self) -> None:
        if self.status not in STATUSES:
            raise ValueError("未知任务状态：%r（允许 %s）" % (self.status, sorted(STATUSES)))

    @property
    def ok(self) -> bool:
        return self.status == STATUS_SUCCEEDED

    @classmethod
    def success(
        cls,
        message: str = "",
        *,
        outputs: Sequence[str] | None = None,
        metrics: dict[str, Any] | None = None,
    ) -> "TaskResult":
        return cls(status=STATUS_SUCCEEDED, message=message, outputs=list(outputs or ()), metrics=dict(metrics or {}))

    @classmethod
    def failure(cls, error: str = "", message: str = "") -> "TaskResult":
        return cls(status=STATUS_FAILED, message=message or error, error=error)

    @classmethod
    def cancelled(cls, message: str = "") -> "TaskResult":
        return cls(status=STATUS_CANCELLED, message=message or "任务已取消")


@runtime_checkable
class Task(Protocol):
    """可执行任务的最小协议：暴露 task_id，并通过 run(ctx) 同步执行。"""

    task_id: str

    def run(self, ctx: RunContext) -> TaskResult: ...


class TaskBase(ABC):
    """任务基类：统一计时、异常归档与结果规范化。"""

    task_id: str = ""
    name: str = ""

    def __init__(self, task_id: str = "", name: str = "") -> None:
        if task_id:
            self.task_id = task_id
        if name:
            self.name = name

    @abstractmethod
    def run(self, ctx: RunContext) -> TaskResult:
        """执行任务；取消时抛 TaskCancelled（或调用 ctx.check_cancelled）。"""

    def execute(self, ctx: RunContext) -> TaskResult:
        """模板方法：调用 run()，把异常/取消转成 TaskResult，并补齐 run_id、duration_s。"""
        started = time.monotonic()
        label = self.task_id or self.name or type(self).__name__
        ctx.logger.info("任务开始：%s", label)
        try:
            result = self.run(ctx)
        except TaskCancelled as exc:
            result = TaskResult.cancelled(str(exc))
        except Exception as exc:  # noqa: BLE001 - 失败要变成结果，不能崩掉 UI/任务线程
            ctx.logger.exception("任务异常：%s", label)
            result = TaskResult.failure(str(exc))
        else:
            if not isinstance(result, TaskResult):
                ctx.logger.error("任务返回类型错误：%s -> %r", label, type(result))
                result = TaskResult.failure("任务必须返回 TaskResult，实际为 %r" % (type(result),))
        if not result.run_id:
            result.run_id = ctx.run_id
        result.duration_s = round(time.monotonic() - started, 6)
        ctx.logger.info("任务结束：%s status=%s duration=%.3fs", label, result.status, result.duration_s)
        return result

    def __call__(self, ctx: RunContext) -> TaskResult:
        return self.execute(ctx)

    def __repr__(self) -> str:
        return "%s(task_id=%r)" % (type(self).__name__, self.task_id or self.name)
