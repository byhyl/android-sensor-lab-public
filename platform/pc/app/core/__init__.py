"""Task / RunContext 基础设施（纯 Python，不依赖 Qt）。"""

from .tasks import (
    STATUSES,
    STATUS_CANCELLED,
    STATUS_FAILED,
    STATUS_SUCCEEDED,
    CancelCallback,
    ProgressCallback,
    RunContext,
    Task,
    TaskBase,
    TaskCancelled,
    TaskResult,
)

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
