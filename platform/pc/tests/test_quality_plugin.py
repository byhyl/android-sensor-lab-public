"""内置质量摘要插件（含 TaskRunner 集成）测试。"""

from __future__ import annotations

import json
import zipfile
from pathlib import Path

import pytest

from pc.app.processing.builtin import QualityPlugin, builtin_plugins
from pc.app.projects import DatasetRecord, ProjectStore
from pc.app.runtime.task_runner import TaskRunner
from pc.app.transfer import import_zip
from pc.app.workspace.runs import RunStore


def write_zip(path: Path, session_id: str, manifest: dict, files: dict[str, str]) -> Path:
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr(session_id + "/session_manifest.json", json.dumps(manifest, ensure_ascii=False))
        for name, text in files.items():
            archive.writestr(session_id + "/" + name, text)
    return path


def build_dataset(workdir, session_id: str = "S_Q_001", manifest: dict | None = None, files: dict[str, str] | None = None) -> DatasetRecord:
    store = ProjectStore(workdir / "project")
    manifest = manifest or {
        "schema": "sensorlab.session/v2",
        "session_id": session_id,
        "profile": {"id": "gnss_ins_quick", "duration_s": 60},
        "app_version": "1.3.0",
    }
    files = files or {
        "imu/accel.csv": "t,x,y,z\n1,0,0,9.8\n2,0,0,9.8\n",
        "imu/gyro.csv": "t,x,y,z\n1,0,0,0\n",
        "quality/quality_report.json": json.dumps({"schema": "sensorlab.quality/v1"}),
    }
    zip_path = write_zip(workdir / "session.zip", session_id, manifest, files)
    return import_zip(store, zip_path)


def test_quality_plugin_summary_and_run(workdir):
    dataset = build_dataset(workdir)
    runner = TaskRunner(RunStore(workdir / "project"))
    plugin = QualityPlugin()

    record, result = runner.run_plugin_sync(plugin, dataset, {"row_limit": 100})

    assert result.status == "succeeded"
    assert result.metrics["streams"] == 2
    assert result.metrics["rows"] == 3
    summary_path = Path(record.path) / "outputs" / "quality_summary.json"
    assert summary_path.exists()
    summary = json.loads(summary_path.read_text(encoding="utf-8"))
    assert summary["schema"] == "sensorlab.quality_summary/v1"
    assert summary["manifest_schema"] == "sensorlab.session/v2"
    assert summary["profile"] == {"id": "gnss_ins_quick", "duration_s": 60}
    assert summary["dataset"]["dataset_id"] == "S_Q_001"
    assert summary["dataset"]["source_hash"] == dataset.source_hash
    assert summary["files"]["count"] == 4
    assert summary["files"]["bytes"] > 0
    assert summary["generated_at"]
    streams = {stream["path"]: stream for stream in summary["streams"]}
    accel_path = next(path for path in streams if path.endswith("accel.csv"))
    assert accel_path.endswith("imu/accel.csv")
    accel = streams[accel_path]
    assert accel["rows"] == 2
    assert accel["columns"] == ["t", "x", "y", "z"]
    assert accel["truncated"] is False
    assert accel["error"] == ""

    run_manifest = json.loads((Path(record.path) / "run.json").read_text(encoding="utf-8"))
    assert run_manifest["status"] == "succeeded"
    assert run_manifest["outputs"][0]["path"] == "outputs/quality_summary.json"
    assert run_manifest["outputs"][0]["sha256"]
    assert str(workdir) not in summary_path.read_text(encoding="utf-8")


def test_quality_plugin_row_limit_truncates(workdir):
    csv_text = "t,x\n" + "".join("%d,1\n" % index for index in range(5))
    dataset = build_dataset(
        workdir,
        session_id="S_Q_LIMIT",
        manifest={"schema": "sensorlab.session/v2", "session_id": "S_Q_LIMIT"},
        files={"imu/accel.csv": csv_text},
    )
    runner = TaskRunner(RunStore(workdir / "project"))
    record, result = runner.run_plugin_sync(QualityPlugin(), dataset, {"row_limit": 2})

    assert result.status == "succeeded"
    summary = json.loads((Path(record.path) / "outputs" / "quality_summary.json").read_text(encoding="utf-8"))
    assert len(summary["streams"]) == 1
    stream = summary["streams"][0]
    assert stream["path"].endswith("imu/accel.csv")
    assert stream["rows"] == 2
    assert stream["truncated"] is True


def test_quality_plugin_validation_and_builtin_list(workdir):
    dataset = build_dataset(workdir)
    plugin = QualityPlugin()
    assert plugin.plugin_id == "builtin.quality"
    assert plugin.input_kinds == frozenset({"session", "calibration"})
    assert [item.plugin_id for item in builtin_plugins()] == ["builtin.quality"]
    assert plugin.validate(dataset, {"row_limit": 10}) == []
    assert any("正整数" in error for error in plugin.validate(dataset, {"row_limit": 0}))
    assert any("超过上限" in error for error in plugin.validate(dataset, {"row_limit": 10_000_000}))
    assert plugin.validate(None, {}) == ["缺少输入数据集"]
    missing = DatasetRecord(
        dataset_id="S_MISSING",
        kind="session",
        source="zip:test.zip",
        imported_at="2026-12-04T00:00:00Z",
        path=str(workdir / "datasets" / "S_MISSING"),
        file_count=0,
        total_bytes=0,
    )
    assert any("不存在" in error for error in plugin.validate(missing, {"row_limit": 10}))


def test_quality_plugin_reads_flat_profile_fields(workdir):
    """Android P1 writes profile_id/name/schema at manifest top level; normalize into profile."""
    dataset = build_dataset(
        workdir,
        session_id="S_Q_PROFILE",
        manifest={
            "schema": "sensorlab.session/v2",
            "session_id": "S_Q_PROFILE",
            "profile_id": "quick_imu",
            "profile_name": "IMU 快速采集",
            "profile_schema": "sensorlab.profile/v1",
        },
        files={"imu/accel.csv": "t,x,y\n1,0,0\n"},
    )
    runner = TaskRunner(RunStore(workdir / "project"))
    record, result = runner.run_plugin_sync(QualityPlugin(), dataset, {"row_limit": 10})
    assert result.status == "succeeded"
    summary = json.loads((Path(record.path) / "outputs" / "quality_summary.json").read_text(encoding="utf-8"))
    assert summary["profile"] == {
        "id": "quick_imu",
        "name": "IMU 快速采集",
        "schema": "sensorlab.profile/v1",
    }
