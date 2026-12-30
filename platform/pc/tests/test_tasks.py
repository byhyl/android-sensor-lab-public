"""Task / RunContext 基础设施测试。"""

from __future__ import annotations

import pytest

from pc.app.core.tasks import RunContext, Task, TaskBase, TaskCancelled, TaskResult


def test_run_context_progress_outputs_and_log(workdir):
    events: list[tuple[float, str]] = []
    ctx = RunContext(
        "run-ctx-1",
        workdir / "runs" / "run-ctx-1",
        progress=lambda percent, message: events.append((percent, message)),
    )
    try:
        assert ctx.outputs_dir.is_dir()
        ctx.report_progress(12.5, "开始")
        ctx.report_progress(200, "结束")
        assert events == [(12.5, "开始"), (100.0, "结束")]
        assert ctx.last_progress == (100.0, "结束")

        output = ctx.output_path("tables/result.csv")
        output.write_text("a,b\n1,2\n", encoding="utf-8")
        assert output.parent.is_dir()
        assert ctx.relative_path(output) == "outputs/tables/result.csv"
        ctx.log("hello run")
    finally:
        ctx.close()

    log_text = (workdir / "runs" / "run-ctx-1" / "run.log").read_text(encoding="utf-8")
    assert "hello run" in log_text
    with pytest.raises(ValueError):
        ctx.output_path("../escape.txt")
    with pytest.raises(ValueError):
        ctx.output_path("C:/absolute.txt")
    with pytest.raises(ValueError):
        ctx.relative_path(workdir / "outside.txt")


def test_run_context_cancel(workdir):
    state = {"cancel": False}
    ctx = RunContext("run-ctx-2", workdir / "runs" / "run-ctx-2", cancel=lambda: state["cancel"])
    try:
        ctx.check_cancelled()
        state["cancel"] = True
        assert ctx.is_cancelled is True
        with pytest.raises(TaskCancelled):
            ctx.check_cancelled()
        state["cancel"] = False
        ctx.request_cancel()
        assert ctx.is_cancelled is True
        with pytest.raises(TaskCancelled):
            ctx.check_cancelled()
    finally:
        ctx.close()


class WriteTask(TaskBase):
    task_id = "write"

    def run(self, ctx):
        path = ctx.output_path("result.txt")
        path.write_text("ok", encoding="utf-8")
        return TaskResult.success(
            message="done",
            outputs=[ctx.relative_path(path)],
            metrics={"rows": 1},
        )


class BoomTask(TaskBase):
    task_id = "boom"

    def run(self, ctx):
        raise RuntimeError("boom")


class CancelTask(TaskBase):
    task_id = "cancel"

    def run(self, ctx):
        ctx.request_cancel()
        ctx.check_cancelled()
        return TaskResult.success()


def test_task_base_execute_success_failure_cancel(workdir):
    ctx = RunContext("run-task-1", workdir / "runs" / "run-task-1")
    try:
        task = WriteTask()
        assert isinstance(task, Task)
        result = task.execute(ctx)
        assert result.ok is True
        assert result.status == "succeeded"
        assert result.run_id == "run-task-1"
        assert result.message == "done"
        assert result.outputs == ["outputs/result.txt"]
        assert result.metrics == {"rows": 1}
        assert result.duration_s >= 0.0

        failed = BoomTask().execute(ctx)
        assert failed.status == "failed"
        assert "boom" in failed.error

        cancelled = CancelTask().execute(ctx)
        assert cancelled.status == "cancelled"
    finally:
        ctx.close()


def test_task_result_factories():
    assert TaskResult.success().ok is True
    assert TaskResult.failure("bad").status == "failed"
    assert TaskResult.cancelled().status == "cancelled"
    with pytest.raises(ValueError):
        TaskResult(status="weird")
