"""IO 数据源统一接口测试（ZIP / ADB 适配器）。"""

from __future__ import annotations

import zipfile
from pathlib import Path

import pytest

from pc.app.io.sources import AdbSource, DatasetSource, SourceItem, ZipSource
from pc.app.projects import ProjectStore
from pc.app.transfer import RemoteDataset, TransferError
from pc.tests.support import make_session_zip, write_session_dataset


def test_zip_source_import_and_receipt(workdir):
    store = ProjectStore(workdir / "project")
    zip_path = make_session_zip(workdir / "session.zip")
    source = ZipSource(store, zip_path)
    assert isinstance(source, DatasetSource)

    items = source.list()
    assert len(items) == 1
    item = items[0]
    assert isinstance(item, SourceItem)
    assert item.source_id == "zip"
    assert item.payload == zip_path

    record = source.fetch(item)
    assert record.dataset_id == "S_TEST_001"
    assert record.kind == "session"

    receipt = source.receipt(record)
    assert receipt["schema"] == "sensorlab.import_receipt/v1"
    assert receipt["source"].startswith("zip:")
    assert any(entry["path"].endswith("accel.csv") for entry in receipt["files"])
    assert [dataset.dataset_id for dataset in store.list()] == ["S_TEST_001"]


def test_zip_source_rejects_path_traversal(workdir):
    store = ProjectStore(workdir / "project")
    evil = workdir / "evil.zip"
    with zipfile.ZipFile(evil, "w") as archive:
        archive.writestr("../evil.txt", "x")
    source = ZipSource(store, evil)
    with pytest.raises(TransferError):
        source.fetch()
    assert store.list() == []


class FakeAdb:
    def __init__(self, payload: RemoteDataset):
        self.payload = payload
        self.calls: list[tuple[str, str | None]] = []

    def list_remote(self, serial=None):
        self.calls.append(("list", serial))
        return [self.payload]

    def pull(self, remote_path, destination, serial=None):
        self.calls.append(("pull", serial))
        write_session_dataset(Path(destination), "S_ADB_001")


def test_adb_source_import_with_fake_adb(workdir):
    store = ProjectStore(workdir / "project")
    payload = RemoteDataset(
        dataset_id="S_ADB_001",
        kind="session",
        remote_path="/sdcard/sessions/S_ADB_001",
        size_bytes=2048,
    )
    adb = FakeAdb(payload)
    source = AdbSource(store, adb=adb, serial="SERIAL123")
    assert isinstance(source, DatasetSource)

    items = source.list()
    assert len(items) == 1
    assert isinstance(items[0].payload, RemoteDataset)

    record = source.fetch(items[0])
    assert record.dataset_id == "S_ADB_001"
    assert record.kind == "session"

    receipt = source.receipt(record.dataset_id)
    assert receipt["schema"] == "sensorlab.import_receipt/v1"
    assert receipt["source"].startswith("adb:")
    assert ("list", "SERIAL123") in adb.calls
    assert ("pull", "SERIAL123") in adb.calls

    with pytest.raises(TransferError):
        source.fetch(None)
