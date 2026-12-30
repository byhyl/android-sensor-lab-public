"""云存储（D 通道）抽象与云同步测试：StorageRegistry / LocalFolder / OSS-Baidu 骨架 / CloudSync。"""

from __future__ import annotations

import json
import zipfile
from pathlib import Path

import pytest

from pc.app.io.cloud_sync import SYNC_SCHEMA, CloudSync, PackedDataset
from pc.app.io.storage import (
    BaiduPanProvider,
    LocalFolderProvider,
    OssProvider,
    StorageError,
    StorageItem,
    StorageNotConfiguredError,
    StorageNotFoundError,
    StorageProvider,
    StorageRegistry,
    validate_remote_path,
)
from pc.app.projects import ProjectStore
from pc.app.transfer import TransferError, import_zip
from pc.tests.support import make_session_zip


def _store_with_dataset(workdir, session_id: str = "S_TEST_001"):
    store = ProjectStore(workdir / "project_a")
    record = import_zip(store, make_session_zip(workdir / "session.zip", session_id))
    return store, record


# ---------------------------------------------------------------------------
# LocalFolderProvider
# ---------------------------------------------------------------------------
def test_local_folder_provider_roundtrip(workdir):
    provider = LocalFolderProvider(workdir / "share")
    assert isinstance(provider, StorageProvider)
    assert provider.provider_id == "local"
    assert provider.name == "本地文件夹"

    source = workdir / "payload.bin"
    source.write_bytes(b"payload-123456")
    item = provider.upload(source, "datasets/payload.bin")
    assert item == StorageItem(
        remote_path="datasets/payload.bin",
        name="payload.bin",
        size=len(b"payload-123456"),
        is_dir=False,
        modified=item.modified,
    )
    assert provider.exists("datasets/payload.bin") and provider.exists("datasets") and provider.exists("")

    assert [entry.remote_path for entry in provider.list("")] == ["datasets"]
    assert provider.list("")[0].is_dir is True
    listed = provider.list("datasets")
    assert [entry.remote_path for entry in listed] == ["datasets/payload.bin"]
    assert listed[0].size == len(b"payload-123456")

    dest = workdir / "downloads" / "payload.bin"
    returned = provider.download("datasets/payload.bin", dest)
    assert returned == dest and dest.read_bytes() == source.read_bytes()

    # 路径以 / 结尾或目标是目录时，自动追加本地文件名；同名上传覆盖
    assert provider.upload(source, "datasets/").remote_path == "datasets/payload.bin"
    source.write_bytes(b"changed-content")
    provider.upload(source, "datasets/payload.bin")
    provider.download("datasets/payload.bin", dest)
    assert dest.read_bytes() == b"changed-content"

    created = provider.mkdir("datasets/new/sub")
    assert created.is_dir and created.remote_path == "datasets/new/sub"
    (provider.root / "datasets" / "new" / "file.txt").write_text("x", encoding="utf-8")
    with pytest.raises(StorageError, match="空目录"):
        provider.delete("datasets/new")
    assert provider.delete("datasets/payload.bin") is True
    assert provider.delete("datasets/payload.bin") is False


def test_local_folder_rejects_path_escape(workdir):
    provider = LocalFolderProvider(workdir / "share")
    outside = workdir / "outside.txt"
    outside.write_text("secret", encoding="utf-8")
    source = workdir / "payload.bin"
    source.write_bytes(b"x")

    bad_paths = (
        "../outside.txt",
        "/abs.txt",
        "a/../../outside.txt",
        r"a\b.txt",
        "C:/x.txt",
        "a//b.txt",
        "..",
    )
    for bad_path in bad_paths:
        with pytest.raises(StorageError):
            provider.upload(source, bad_path)
        with pytest.raises(StorageError):
            provider.download(bad_path, workdir / "x.bin")
        with pytest.raises(StorageError):
            provider.delete(bad_path)
        with pytest.raises(StorageError):
            provider.mkdir(bad_path)
    with pytest.raises(StorageError):
        provider.list("../")
    assert outside.read_text(encoding="utf-8") == "secret"
    assert not (workdir / "x.bin").exists()

    assert validate_remote_path("ok/path.zip") == "ok/path.zip"
    assert validate_remote_path("") == ""
    for bad in ("../x", "/x", "a/../b", r"a\b", "C:/x", "a//b", ".."):
        with pytest.raises(StorageError):
            validate_remote_path(bad)
    with pytest.raises(StorageError, match="不能为空"):
        validate_remote_path("", allow_empty=False)


def test_local_folder_list_missing_and_prefix(workdir):
    provider = LocalFolderProvider(workdir / "share")
    with pytest.raises(StorageNotFoundError, match="不存在"):
        provider.list("missing")
    nested = provider.root / "a"
    nested.mkdir()
    (nested / "b.txt").write_text("b", encoding="utf-8")
    assert [(item.remote_path, item.is_dir) for item in provider.list("a")] == [("a/b.txt", False)]
    with pytest.raises(StorageError, match="不存在|不是文件"):
        provider.download("a", workdir / "a.bin")


# ---------------------------------------------------------------------------
# Registry / OSS / Baidu
# ---------------------------------------------------------------------------
def test_storage_registry_register_and_lookup(workdir):
    registry = StorageRegistry()
    local = LocalFolderProvider(workdir / "share")
    assert registry.register(local) is local
    assert registry.get("local") is local
    assert registry.find("local") is local
    assert registry.list() == [local]
    assert registry.ids() == ["local"]
    assert "local" in registry and len(registry) == 1

    with pytest.raises(StorageError, match="已注册"):
        registry.register(LocalFolderProvider(workdir / "share2"))

    replacement = LocalFolderProvider(workdir / "share2")
    registry.register(replacement, replace=True)
    assert registry.get("local") is replacement
    with pytest.raises(StorageError, match="未找到"):
        registry.get("oss")
    assert registry.unregister("local") is True
    assert registry.unregister("local") is False
    assert len(registry) == 0


def test_oss_and_baidu_skeletons_raise_not_configured(workdir):
    source = workdir / "payload.zip"
    source.write_bytes(b"PK\x03\x04")

    oss = OssProvider()
    assert oss.provider_id == "oss" and oss.configured is False
    with pytest.raises(StorageNotConfiguredError):
        oss.list("")
    with pytest.raises(NotImplementedError, match="尚未接入|后续"):
        oss.upload(source, "x.zip")
    with pytest.raises(StorageError):
        oss.exists("")
    configured = OssProvider(
        bucket="sensorlab",
        endpoint="oss-cn-hangzhou.aliyuncs.com",
        access_key_id="AKID",
        access_key_secret="SECRET",
    )
    assert configured.configured is True
    with pytest.raises(NotImplementedError, match="后续|尚未接入"):
        configured.download("x.zip", workdir / "x.zip")

    baidu = BaiduPanProvider()
    assert baidu.provider_id == "baidu" and baidu.configured is False
    with pytest.raises(StorageNotConfiguredError):
        baidu.mkdir("folder")
    with pytest.raises(NotImplementedError):
        baidu.delete("x.zip")
    assert isinstance(StorageNotConfiguredError("x"), StorageError)


# ---------------------------------------------------------------------------
# CloudSync：打包 -> 上传 -> 下载 -> 导入 -> 同步记录
# ---------------------------------------------------------------------------
def test_cloud_sync_pack_upload_and_records(workdir):
    store, record = _store_with_dataset(workdir)
    provider = LocalFolderProvider(workdir / "share")
    sync = CloudSync(store, provider, remote_prefix="sensorlab")
    assert sync.provider_id == "local"

    progress: list[str] = []
    upload = sync.upload_dataset(record.dataset_id, progress=progress.append)
    assert upload.status == "ok" and upload.direction == "upload"
    assert upload.remote_path == "sensorlab/S_TEST_001.zip"
    assert upload.bytes > 0 and len(upload.sha256) == 64
    assert provider.exists(upload.remote_path)
    assert any("打包" in text for text in progress)
    assert progress[-1].startswith("云上传完成")

    remote_zip = provider.root / "sensorlab" / "S_TEST_001.zip"
    with zipfile.ZipFile(remote_zip) as archive:
        names = archive.namelist()
        assert "S_TEST_001/session_manifest.json" in names
        assert any(name.endswith("imu/accel.csv") for name in names)
        assert all("import_receipt.json" not in name for name in names)

    records = sync.sync_records()
    assert len(records) == 1 and records[0].schema == SYNC_SCHEMA
    assert records[0].status == "ok" and records[0].dataset_id == record.dataset_id
    log_lines = sync.log_path.read_text(encoding="utf-8").splitlines()
    assert len(log_lines) == 1 and json.loads(log_lines[0])["direction"] == "upload"
    assert [item.remote_path for item in sync.list_remote()] == ["sensorlab/S_TEST_001.zip"]

    packed = sync.pack_dataset(record.dataset_id, workdir / "manual.zip")
    assert isinstance(packed, PackedDataset) and packed.dataset_id == record.dataset_id
    assert packed.bytes == (workdir / "manual.zip").stat().st_size and len(packed.sha256) == 64
    assert [path.name for path in store.root.iterdir() if path.name.startswith("_cloud_")] == []


def test_cloud_sync_download_import_roundtrip(workdir):
    store_a, record = _store_with_dataset(workdir)
    provider = LocalFolderProvider(workdir / "share")
    sync_a = CloudSync(store_a, provider, remote_prefix="sensorlab")
    upload = sync_a.upload_dataset(record.dataset_id)

    store_b = ProjectStore(workdir / "project_b")
    sync_b = CloudSync(store_b, provider, remote_prefix="sensorlab")
    progress: list[str] = []
    imported = sync_b.download_dataset(upload.remote_path, progress=progress.append)
    assert imported.dataset_id == record.dataset_id
    assert imported.kind == "session"
    assert [item.dataset_id for item in store_b.list()] == [record.dataset_id]
    assert imported.source.startswith("zip:")
    receipt = json.loads((Path(imported.path) / "import_receipt.json").read_text(encoding="utf-8"))
    assert receipt["schema"] == "sensorlab.import_receipt/v1"
    assert receipt["file_count"] == imported.file_count

    record_entry = sync_b.sync_records()[-1]
    assert record_entry.direction == "download" and record_entry.status == "ok"
    assert record_entry.bytes == upload.bytes
    assert any("下载" in text for text in progress)
    assert [path.name for path in store_b.root.iterdir() if path.name.startswith("_cloud_")] == []


def test_cloud_sync_failure_records_and_validation(workdir):
    store, _record = _store_with_dataset(workdir)
    provider = LocalFolderProvider(workdir / "share")
    sync = CloudSync(store, provider)

    with pytest.raises(TransferError, match="不存在"):
        sync.upload_dataset("S_MISSING")
    with pytest.raises(StorageNotFoundError):
        sync.download_dataset("missing.zip")
    records = sync.sync_records()
    assert [entry.status for entry in records] == ["error", "error"]
    assert records[0].direction == "upload" and "S_MISSING" in records[0].error
    assert records[1].direction == "download" and records[1].error

    with pytest.raises(TransferError, match="非法"):
        sync.pack_dataset("../evil")
    with pytest.raises(StorageError, match="非法|片段|绝对"):
        CloudSync(store, provider, remote_prefix="../bad")
    assert [path.name for path in store.root.iterdir() if path.name.startswith("_cloud_")] == []
