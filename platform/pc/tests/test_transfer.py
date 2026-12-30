"""Transfer / project store tests."""

from __future__ import annotations

import io
import json
import zipfile
from pathlib import Path

import pytest

from pc.app.projects import ProjectStore, detect_dataset
from pc.app.transfer import TransferError, import_zip


def make_session_zip(path: Path, session_id: str = "S_TEST_001") -> Path:
    payloads = {
        session_id + "/session_manifest.json": json.dumps(
            {"schema": "sensorlab.session/v1", "session_id": session_id, "created_utc_millis": 1},
            ensure_ascii=False,
        ),
        session_id + "/imu/accel.csv": "timestamp_ns,v0,v1,v2\n1,0.1,0.2,9.8\n2,0.1,0.2,9.8\n",
        session_id + "/quality/quality_report.json": json.dumps({"schema": "sensorlab.quality/v1"}),
    }
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, text in payloads.items():
            archive.writestr(name, text)
    return path


def test_zip_import_roundtrip(workdir):
    store = ProjectStore(workdir / "projects")
    zip_path = make_session_zip(workdir / "session.zip")
    record = import_zip(store, zip_path)
    assert record.dataset_id == "S_TEST_001"
    assert record.kind == "session"
    assert record.file_count >= 3
    assert record.total_bytes > 0
    record_path = Path(record.path)
    assert (record_path / "import_receipt.json").exists()
    receipt = json.loads((record_path / "import_receipt.json").read_text(encoding="utf-8"))
    assert receipt["schema"] == "sensorlab.import_receipt/v1"
    assert any(item["path"].endswith("accel.csv") for item in receipt["files"])
    listed = store.list()
    assert len(listed) == 1 and listed[0].dataset_id == "S_TEST_001"
    with pytest.raises(FileExistsError):
        import_zip(store, zip_path)


def test_zip_rejects_path_traversal(workdir):
    store = ProjectStore(workdir / "projects")
    zip_path = workdir / "evil.zip"
    with zipfile.ZipFile(zip_path, "w") as archive:
        archive.writestr("../evil.txt", "x")
    with pytest.raises(TransferError):
        import_zip(store, zip_path)


def test_zip_rejects_unknown_dataset(workdir):
    store = ProjectStore(workdir / "projects")
    zip_path = workdir / "unknown.zip"
    with zipfile.ZipFile(zip_path, "w") as archive:
        archive.writestr("random/data.bin", "x")
    with pytest.raises(TransferError):
        import_zip(store, zip_path)


def test_detect_dataset_calibration(workdir):
    manifest = workdir / "DS_TEST_001" / "capture_manifest.json"
    manifest.parent.mkdir(parents=True)
    manifest.write_text(
        json.dumps({"schema": "sensorlab.calib_capture/v1", "dataset_id": "DS_TEST_001"}),
        encoding="utf-8",
    )
    dataset_id, kind, schema = detect_dataset(workdir)
    assert (dataset_id, kind) == ("DS_TEST_001", "calibration")
    assert schema == "sensorlab.calib_capture/v1"


def test_store_delete(workdir):
    store = ProjectStore(workdir / "projects")
    record = import_zip(store, make_session_zip(workdir / "session.zip"))
    assert store.delete(record.dataset_id) is True
    assert store.list() == []


def test_import_session_manifest_v2(workdir):
    """Android P0 upgraded session_manifest to sensorlab.session/v2; PC must import it."""
    store = ProjectStore(workdir / "projects")
    session_id = "S_TEST_V2"
    zip_path = workdir / "v2.zip"
    manifest = {
        "schema": "sensorlab.session/v2",
        "schema_version": 2,
        "app_version": "1.0",
        "app_version_name": "1.3.0-online",
        "session_id": session_id,
        "device": {"model": "DemoPhone", "manufacturer": "ExampleVendor"},
        "files": {"imu/accel.csv": "sha256"},
    }
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr(session_id + "/session_manifest.json", json.dumps(manifest, ensure_ascii=False))
        archive.writestr(session_id + "/imu/accel.csv", "timestamp_ns,v0\n1,0.1\n")
    record = import_zip(store, zip_path)
    assert record.dataset_id == session_id
    assert record.kind == "session"
    receipt = json.loads((Path(record.path) / "import_receipt.json").read_text(encoding="utf-8"))
    assert receipt["manifest_schema"] == "sensorlab.session/v2"
