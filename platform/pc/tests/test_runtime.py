"""TaskRunner 同步模式测试：自动建 run、状态归档、信号转发、取消与关闭。"""

from __future__ import annotations

import json
import threading
import time
from pathlib import Path

import pytest

from pc.app.core.tasks import TaskBase, TaskResult
from pc.app.projects import DatasetRecord
from pc.app.runtime.task_runner import TaskRunner
from pc.app.workspace.runs import RunStore


def make_dataset(workdir) -> DatasetRecord:
    root = workdir / "datasets" / "S_RUN_001"
    root.mkdir(parents=True, exist_ok=True)
    (root / "data.csv").write_text("t,x\n1,0.1\n", encoding="utf-8")
    return DatasetRecord(
        dataset_id="S_RUN_001",
        kind="session",
        source="zip:run.zip",
        imported_at="2026-12-04T00:00:00Z",
        path=str(root),
        file_count=1,
        total_bytes=12,
        manifest_schema="sensorlab.session/v1",
        source_hash="abc123",
    )


class WritePlugin:
    plugin_id = "test.write"
    name = "写文件插件"
    version = "0.1.0"
    input_kinds = {"session"}
    output_kinds = {"report"}

    def default_params(self):
        return {"label": "hello"}

    def validate(self, dataset, params):
        return []

    def run(self, ctx, dataset, params):
        ctx.report_progress(50.0, "写一半")
        output = ctx.output_path("report.txt")
        output.write_text(str(params.get("label", "")), encoding="utf-8")
        ctx.report_progress(100.0, "完成")
        return TaskResult.success(message="ok", outputs=[ctx.relative_path(output)], metrics={"rows": 1})


class BoomPlugin(WritePlugin):
    plugin_id = "test.boom"

    def run(self, ctx, dataset, params):
        raise RuntimeError("boom")


class CancelPlugin(WritePlugin):
    plugin_id = "test.cancel"

    def run(self, ctx, dataset, params):
        ctx.request_cancel()
        ctx.check_cancelled()
        return TaskResult.success()


class AsyncPlugin(WritePlugin):
    plugin_id = "test.async"

    def __init__(self):
        self.thread_id: int | None = None

    def run(self, ctx, dataset, params):
        self.thread_id = threading.get_ident()
        return super().run(ctx, dataset, params)


class SlowCancelPlugin(WritePlugin):
    plugin_id = "test.async-cancel"

    def run(self, ctx, dataset, params):
        for _ in range(500):
            time.sleep(0.01)
            ctx.check_cancelled()
        return TaskResult.success()


_QT_APP = None


def _ensure_qt_app():
    global _QT_APP
    from PySide6.QtCore import QCoreApplication

    if _QT_APP is None:
        _QT_APP = QCoreApplication.instance() or QCoreApplication([])
    return _QT_APP


class WriteTask(TaskBase):
    task_id = "test.task"
    name = "写任务"

    def run(self, ctx):
        output = ctx.output_path("task.txt")
        output.write_text("task", encoding="utf-8")
        return TaskResult.success(outputs=[ctx.relative_path(output)])


def test_runner_sync_success_creates_run_and_forwards_signals(workdir):
    store = RunStore(workdir / "project")
    runner = TaskRunner(store)
    started: list[str] = []
    progress: list[tuple[str, float, str]] = []
    finished: list[tuple[str, object]] = []
    runner.started.connect(started.append)
    runner.progress.connect(lambda run_id, percent, message: progress.append((run_id, percent, message)))
    runner.finished.connect(lambda run_id, result: finished.append((run_id, result)))

    record, result = runner.run_plugin_sync(WritePlugin(), make_dataset(workdir))

    assert result.ok is True
    assert result.status == "succeeded"
    assert started == [record.run_id]
    assert finished and finished[0][0] == record.run_id
    assert [event[1] for event in progress] == [50.0, 100.0]
    assert runner.is_running(record.run_id) is False

    manifest = json.loads((Path(record.path) / "run.json").read_text(encoding="utf-8"))
    assert manifest["status"] == "succeeded"
    assert manifest["plugin_id"] == "test.write"
    assert manifest["plugin_version"] == "0.1.0"
    assert manifest["params"] == {"label": "hello"}
    assert manifest["input"]["dataset_id"] == "S_RUN_001"
    assert manifest["input"]["source_hash"] == "abc123"
    assert manifest["outputs"][0]["path"] == "outputs/report.txt"
    assert manifest["outputs"][0]["size"] == len(b"hello")
    assert manifest["outputs"][0]["sha256"]
    assert manifest["tool_versions"]["python"]


def test_runner_sync_failure_writes_failed_run(workdir):
    store = RunStore(workdir / "project")
    runner = TaskRunner(store)
    failed: list[tuple[str, str]] = []
    runner.failed.connect(lambda run_id, message: failed.append((run_id, message)))

    record, result = runner.run_plugin_sync(BoomPlugin(), make_dataset(workdir))

    assert result.status == "failed"
    assert "boom" in result.error
    assert failed and failed[0][0] == record.run_id
    assert "boom" in failed[0][1]
    manifest = json.loads((Path(record.path) / "run.json").read_text(encoding="utf-8"))
    assert manifest["status"] == "failed"
    assert "boom" in manifest["error"]


def test_runner_sync_supports_taskbase(workdir):
    store = RunStore(workdir / "project")
    runner = TaskRunner(store)
    record, result = runner.run_task_sync(WriteTask(), make_dataset(workdir))

    assert result.status == "succeeded"
    assert result.run_id == record.run_id
    manifest = json.loads((Path(record.path) / "run.json").read_text(encoding="utf-8"))
    assert manifest["plugin_id"] == "test.task"
    assert manifest["outputs"][0]["path"] == "outputs/task.txt"
    assert manifest["outputs"][0]["size"] == len(b"task")


def test_runner_async_uses_thread_pool_and_forwards_signals(workdir):
    from PySide6.QtCore import QEventLoop, QTimer

    _ensure_qt_app()
    store = RunStore(workdir / "project")
    runner = TaskRunner(store)
    plugin = AsyncPlugin()
    finished: list[tuple[str, object]] = []
    loop = QEventLoop()
    runner.finished.connect(lambda run_id, result: (finished.append((run_id, result)), loop.quit()))
    runner.failed.connect(lambda _run_id, _message: loop.quit())
    timer = QTimer()
    timer.setSingleShot(True)
    timer.timeout.connect(loop.quit)
    timer.start(5000)

    run_id = runner.submit_plugin(plugin, make_dataset(workdir))
    loop.exec()
    timer.stop()
    runner.shutdown()

    assert finished, "异步运行未在超时前完成"
    assert finished[0][0] == run_id
    assert plugin.thread_id is not None
    assert plugin.thread_id != threading.get_ident()
    assert runner.is_running(run_id) is False
    record = store.load(run_id)
    assert record.status == "succeeded"
    assert record.outputs[0]["path"] == "outputs/report.txt"


def test_runner_async_cancel_through_runner(workdir):
    from PySide6.QtCore import QEventLoop, QTimer

    _ensure_qt_app()
    store = RunStore(workdir / "project")
    runner = TaskRunner(store)
    cancelled: list[str] = []
    loop = QEventLoop()
    runner.cancelled.connect(lambda run_id: (cancelled.append(run_id), loop.quit()))
    runner.finished.connect(lambda _run_id, _result: loop.quit())
    timer = QTimer()
    timer.setSingleShot(True)
    timer.timeout.connect(loop.quit)
    timer.start(5000)

    run_id = runner.submit_plugin(SlowCancelPlugin(), make_dataset(workdir))
    QTimer.singleShot(100, lambda: runner.cancel(run_id))
    loop.exec()
    timer.stop()
    runner.shutdown()

    assert cancelled == [run_id]
    assert store.load(run_id).status == "cancelled"


def test_runner_cancellation_and_shutdown_guard(workdir):
    store = RunStore(workdir / "project")
    runner = TaskRunner(store)
    cancelled: list[str] = []
    runner.cancelled.connect(cancelled.append)

    record, result = runner.run_plugin_sync(CancelPlugin(), make_dataset(workdir))
    assert result.status == "cancelled"
    assert cancelled == [record.run_id]
    manifest = json.loads((Path(record.path) / "run.json").read_text(encoding="utf-8"))
    assert manifest["status"] == "cancelled"

    assert runner.cancel("not-a-run") is False
    assert runner.active_run_ids() == []
    runner.shutdown()
    with pytest.raises(RuntimeError):
        runner.run_plugin_sync(WritePlugin(), make_dataset(workdir))
