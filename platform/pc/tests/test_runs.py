"""Workspace 运行记录（run.json）测试：schema、状态、输出哈希、路径安全。"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path

import pytest

from pc.app.projects import ProjectStore
from pc.app.transfer import import_zip
from pc.app.workspace.runs import RUN_SCHEMA, STATUS_SUCCEEDED, RunStore
from pc.tests.support import make_session_zip


def test_run_store_records_outputs_and_hashes(workdir):
    project_root = workdir / "project"
    project_store = ProjectStore(project_root)
    dataset = import_zip(project_store, make_session_zip(workdir / "session.zip"))

    store = RunStore(project_root)
    assert store.runs_dir == project_root / "runs"
    # runs/ 与 datasets/ 平级
    assert (project_root / "datasets").is_dir()
    assert store.runs_dir.is_dir()

    run = store.create(
        "quality.report",
        plugin_name="质量报告",
        plugin_version="0.2.0",
        params={"window": 5},
        dataset=dataset,
    )
    assert run.status == "running"
    assert run.dataset_id == dataset.dataset_id
    assert run.source_hash == dataset.source_hash
    assert run.source_hash != ""
    assert run.path == str(project_root / "runs" / run.run_id)

    report = Path(run.path) / "outputs" / "nested" / "report.json"
    report.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps({"ok": True}).encode("utf-8")
    report.write_bytes(payload)

    finished = store.finish(run, STATUS_SUCCEEDED)
    assert finished.ok is True
    assert finished.finished_at
    assert finished.duration_s >= 0.0

    manifest = Path(finished.path) / "run.json"
    data = json.loads(manifest.read_text(encoding="utf-8"))
    assert data["schema"] == RUN_SCHEMA
    assert data["status"] == "succeeded"
    assert data["plugin_id"] == "quality.report"
    assert data["plugin_version"] == "0.2.0"
    assert data["input"]["dataset_id"] == dataset.dataset_id
    assert data["input"]["source_hash"] == dataset.source_hash
    assert data["params"] == {"window": 5}
    assert data["created_at"] and data["started_at"] and data["finished_at"]
    assert data["tool_versions"]["python"]
    assert data["tool_versions"]["platform"]
    assert len(data["outputs"]) == 1
    entry = data["outputs"][0]
    assert entry["path"] == "outputs/nested/report.json"
    assert entry["size"] == len(payload)
    assert entry["sha256"] == hashlib.sha256(payload).hexdigest()

    loaded = store.load(run.run_id)
    assert loaded.plugin_id == "quality.report"
    assert loaded.outputs == data["outputs"]
    assert loaded.source_hash == dataset.source_hash
    assert loaded.output_paths() == [Path(finished.path) / "outputs" / "nested" / "report.json"]
    assert [record.run_id for record in store.list()] == [run.run_id]


def test_run_store_failed_status_and_listing(workdir):
    store = RunStore(workdir / "project")
    first = store.create("plugin.alpha", run_id="20260101T000000Z_aaaaaaa1")
    second = store.create("plugin.beta", run_id="20260102T000000Z_bbbbbbb2")
    store.finish(first, "failed", error="算法崩溃")

    loaded = store.load(first.run_id)
    assert loaded.status == "failed"
    assert loaded.error == "算法崩溃"
    assert loaded.finished is True
    assert loaded.created_at and loaded.finished_at
    assert [record.run_id for record in store.list()] == [second.run_id, first.run_id]

    with pytest.raises(ValueError):
        store.finish(first, "running")
    with pytest.raises(FileNotFoundError):
        store.load("20260103T000000Z_cccccccc")
    with pytest.raises(FileExistsError):
        store.create("plugin.alpha", run_id=first.run_id)


def test_run_store_rejects_bad_run_ids_and_schema(workdir):
    store = RunStore(workdir / "project")
    for bad in ("", "..", "../evil", "a/b", "a\\b", "C:evil"):
        with pytest.raises(ValueError):
            store.run_path(bad)

    run_dir = store.runs_dir / "20260101T000000Z_cafebabe"
    run_dir.mkdir(parents=True)
    (run_dir / "run.json").write_text(
        json.dumps({"schema": "sensorlab.run/v2", "run_id": run_dir.name}),
        encoding="utf-8",
    )
    with pytest.raises(ValueError):
        store.load(run_dir.name)
    assert store.exists(run_dir.name) is True
    assert store.exists("20260101T000000Z_00000000") is False
