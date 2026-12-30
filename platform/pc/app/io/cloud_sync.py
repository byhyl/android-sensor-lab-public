"""云同步服务（D 通道）：ProjectStore 数据集 ZIP 打包/上传、远程 ZIP 下载导入、同步记录。

* 打包：读取项目库中已导入数据集（校验 import_receipt.json），生成顶层带 {dataset_id}/ 前缀的
  ZIP（排除 import_receipt.json 与符号链接），供任何 StorageProvider 上传；
* 下载导入：从 provider 下载远程 ZIP 后复用 transfer.import_zip（路径穿越校验/类型识别/回执）；
* 同步记录：store.root/cloud_sync/sync_log.jsonl 追加 JSONL，direction=upload/download，
  成功与失败都会记录 status/error，便于 UI 与后续对账；
* staging 一律放在 store.root 下（不用系统临时目录），结束即清理。

不做 UI，不新增第三方依赖；provider 契约见 pc/app/io/storage.py。
"""

from __future__ import annotations

import json
import re
import shutil
import uuid
import zipfile
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

from ..projects import DatasetRecord, ProjectStore, sha256_file, utc_now_iso
from ..transfer import TransferError, import_zip
from .sources import ProgressCallback, read_receipt
from .storage import StorageError, StorageItem, StorageProvider, join_remote_path, validate_remote_path

__all__ = [
    "CloudSync",
    "PackedDataset",
    "SYNC_SCHEMA",
    "SyncRecord",
]

SYNC_SCHEMA = "sensorlab.cloud_sync/v1"
SYNC_DIR = "cloud_sync"
SYNC_LOG = "sync_log.jsonl"

_DATASET_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")


@dataclass
class PackedDataset:
    """打包结果：ZIP 路径、SHA-256 与字节数。"""

    dataset_id: str
    zip_path: Path
    sha256: str
    bytes: int

    @property
    def name(self) -> str:
        return self.zip_path.name


@dataclass
class SyncRecord:
    """一条云同步记录（上传/下载方向、结果、哈希），可 JSONL 持久化。"""

    schema: str
    direction: str
    dataset_id: str
    provider_id: str
    remote_path: str
    local_path: str
    bytes: int
    sha256: str
    created_at: str
    status: str = "ok"
    error: str = ""

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "SyncRecord":
        return cls(
            schema=str(data.get("schema") or SYNC_SCHEMA),
            direction=str(data.get("direction") or ""),
            dataset_id=str(data.get("dataset_id") or ""),
            provider_id=str(data.get("provider_id") or ""),
            remote_path=str(data.get("remote_path") or ""),
            local_path=str(data.get("local_path") or ""),
            bytes=int(data.get("bytes") or 0),
            sha256=str(data.get("sha256") or ""),
            created_at=str(data.get("created_at") or ""),
            status=str(data.get("status") or "ok"),
            error=str(data.get("error") or ""),
        )


def _human_bytes(size: int) -> str:
    if size >= 1024 * 1024 * 1024:
        return "%.2f GB" % (size / (1024.0 ** 3))
    if size >= 1024 * 1024:
        return "%.2f MB" % (size / (1024.0 ** 2))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % int(size)


class CloudSync:
    """把 ProjectStore 数据集与 StorageProvider 连接起来的同步服务。"""

    def __init__(
        self,
        store: ProjectStore,
        provider: StorageProvider,
        remote_prefix: str = "",
        log_path: str | Path | None = None,
    ):
        self.store = store
        self.provider = provider
        self.remote_prefix = validate_remote_path(remote_prefix) if remote_prefix else ""
        self.log_path = (
            Path(str(log_path))
            if log_path is not None
            else self.store.root / SYNC_DIR / SYNC_LOG
        )

    @property
    def provider_id(self) -> str:
        return str(getattr(self.provider, "provider_id", "") or "unknown")

    # -- 远程路径 ---------------------------------------------------------
    def remote_path_for(self, dataset_id: str | DatasetRecord) -> str:
        """默认远程路径：<remote_prefix>/<dataset_id>.zip。"""
        dataset_id = self._coerce_dataset_id(dataset_id)
        return join_remote_path(self.remote_prefix, dataset_id + ".zip")

    def list_remote(self, prefix: str | None = None) -> list[StorageItem]:
        """列举远程条目；prefix 为空时使用构造时的 remote_prefix。"""
        target = self.remote_prefix if prefix is None else validate_remote_path(prefix)
        return self.provider.list(target)

    # -- 打包 -------------------------------------------------------------
    def pack_dataset(
        self,
        dataset_id: str | DatasetRecord,
        dest_zip: str | Path | None = None,
    ) -> PackedDataset:
        """把已导入数据集打包为 ZIP（顶层 {dataset_id}/ 前缀），返回路径/SHA-256/大小。

        dest_zip 为空时写到 store.root/_cloud_staging_<uuid>/ 下（调用方负责清理）。
        """
        dataset_id = self._coerce_dataset_id(dataset_id)
        source = self._dataset_dir(dataset_id)
        read_receipt(self.store, dataset_id)  # 复用回执：确认是已导入项目数据集
        if dest_zip is None:
            destination = self.store.root / ("_cloud_staging_" + uuid.uuid4().hex) / (dataset_id + ".zip")
        else:
            destination = Path(str(dest_zip))
        try:
            destination.parent.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            raise TransferError("无法创建打包目录：%s（%s）" % (destination.parent, exc)) from exc

        try:
            source_resolved = source.resolve()
            # import_zip 入库的数据集可能自带一层 {dataset_id}/（zip 顶层前缀），
            # 打包时统一收敛为规范布局：ZIP 顶层恰好一层 {dataset_id}/。
            base = source / dataset_id if (source / dataset_id).is_dir() else source
            base_resolved = base.resolve()
            if source_resolved != base_resolved and source_resolved not in base_resolved.parents:
                raise TransferError("数据集目录结构异常，拒绝打包：" + dataset_id)
            entries: list[tuple[Path, str]] = []
            for item in sorted(base.rglob("*")):
                if not item.is_file():
                    continue
                if item.name == "import_receipt.json":
                    continue
                if item.is_symlink():
                    raise TransferError("数据集包含符号链接，拒绝打包：" + item.as_posix())
                try:
                    resolved = item.resolve()
                except OSError as exc:
                    raise TransferError("无法解析数据集文件：%s（%s）" % (item, exc)) from exc
                if base_resolved not in resolved.parents:
                    raise TransferError("数据集包含越界文件，拒绝打包：" + item.as_posix())
                relative = item.relative_to(base).as_posix()
                entries.append((item, dataset_id + "/" + relative))
            if not entries:
                raise TransferError("数据集为空，无法打包：" + dataset_id)
            with zipfile.ZipFile(destination, "w", zipfile.ZIP_DEFLATED) as archive:
                for item, archive_name in entries:
                    archive.write(item, archive_name)
        except (OSError, zipfile.BadZipFile) as exc:
            try:
                destination.unlink()
            except OSError:
                pass
            raise TransferError("打包数据集失败：%s（%s）" % (dataset_id, exc)) from exc
        try:
            digest = sha256_file(destination)
            size = destination.stat().st_size
        except OSError as exc:
            raise TransferError("读取打包结果失败：%s（%s）" % (destination, exc)) from exc
        return PackedDataset(dataset_id=dataset_id, zip_path=destination, sha256=digest, bytes=size)

    # -- 上传 -------------------------------------------------------------
    def upload_dataset(
        self,
        dataset_id: str | DatasetRecord,
        remote_path: str | None = None,
        progress: ProgressCallback | None = None,
    ) -> SyncRecord:
        """打包并上传一个数据集；成功/失败都写同步记录。"""
        dataset_id = self._coerce_dataset_id(dataset_id)
        remote = self._remote_target(dataset_id, remote_path)
        record = self._new_record("upload", dataset_id, remote)
        staging = self.store.root / ("_cloud_staging_" + uuid.uuid4().hex)
        try:
            staging.mkdir(parents=True, exist_ok=True)
            if progress:
                progress("正在打包数据集 " + dataset_id + " ...")
            packed = self.pack_dataset(dataset_id, staging / (dataset_id + ".zip"))
            record.bytes = packed.bytes
            record.sha256 = packed.sha256
            record.local_path = str(packed.zip_path)
            self._ensure_remote_parent(remote)
            if progress:
                progress("正在上传 %s（%s）..." % (dataset_id, _human_bytes(packed.bytes)))
            self.provider.upload(packed.zip_path, remote)
            self._append(record)
            if progress:
                progress("云上传完成：" + dataset_id)
            return record
        except Exception as exc:
            record.status = "error"
            record.error = str(exc)
            try:
                self._append(record)
            except Exception:
                pass
            raise
        finally:
            shutil.rmtree(staging, ignore_errors=True)

    # -- 下载导入 ---------------------------------------------------------
    def download_dataset(
        self,
        remote_path: str,
        progress: ProgressCallback | None = None,
    ) -> DatasetRecord:
        """下载远程 ZIP 到 staging 并 import_zip 入库；成功/失败都写同步记录。"""
        remote = validate_remote_path(remote_path, allow_empty=False)
        remote_name = remote.rsplit("/", 1)[-1]
        record = self._new_record("download", Path(remote_name).stem, remote)
        staging = self.store.root / ("_cloud_download_" + uuid.uuid4().hex)
        try:
            staging.mkdir(parents=True, exist_ok=True)
            zip_path = staging / self._safe_zip_name(remote_name)
            if progress:
                progress("正在下载远程数据包 " + remote + " ...")
            self.provider.download(remote, zip_path)
            try:
                record.bytes = zip_path.stat().st_size
                record.sha256 = sha256_file(zip_path)
            except OSError as exc:
                raise TransferError("读取下载结果失败：%s（%s）" % (zip_path, exc)) from exc
            if progress:
                progress("正在导入 " + zip_path.name + " ...")
            dataset_record = import_zip(self.store, zip_path)
            record.dataset_id = dataset_record.dataset_id
            record.local_path = dataset_record.path
            self._append(record)
            if progress:
                progress("云导入完成：" + dataset_record.dataset_id)
            return dataset_record
        except Exception as exc:
            record.status = "error"
            record.error = str(exc)
            try:
                self._append(record)
            except Exception:
                pass
            raise
        finally:
            shutil.rmtree(staging, ignore_errors=True)

    # -- 同步记录 ---------------------------------------------------------
    def sync_records(self, limit: int = 100) -> list[SyncRecord]:
        """读取同步记录（按时间顺序，返回最近 limit 条）。"""
        if limit is not None and int(limit) <= 0:
            return []
        if not self.log_path.exists():
            return []
        try:
            lines = self.log_path.read_text(encoding="utf-8").splitlines()
        except OSError as exc:
            raise StorageError("读取云同步记录失败：%s（%s）" % (self.log_path, exc)) from exc
        records: list[SyncRecord] = []
        for line in lines:
            text = line.strip()
            if not text:
                continue
            try:
                data = json.loads(text)
            except ValueError:
                continue
            if isinstance(data, dict):
                records.append(SyncRecord.from_dict(data))
        if limit is None:
            return records
        return records[-int(limit):]

    # -- 内部辅助 ---------------------------------------------------------
    def _coerce_dataset_id(self, dataset: str | DatasetRecord) -> str:
        raw = dataset.dataset_id if isinstance(dataset, DatasetRecord) else str(dataset or "")
        dataset_id = raw.strip()
        if not dataset_id:
            raise TransferError("数据集 id 不能为空")
        if not _DATASET_ID_RE.fullmatch(dataset_id) or ".." in dataset_id:
            raise TransferError("数据集 id 含非法字符（只允许字母、数字和 ._-）：" + dataset_id)
        return dataset_id

    def _dataset_dir(self, dataset_id: str) -> Path:
        path = self.store.dataset_path(dataset_id)
        if not path.is_dir():
            raise TransferError("数据集不存在：" + dataset_id)
        return path

    def _remote_target(self, dataset_id: str, remote_path: str | None) -> str:
        if remote_path is None:
            return self.remote_path_for(dataset_id)
        normalized = validate_remote_path(remote_path)
        if not normalized or str(remote_path).endswith("/"):
            return join_remote_path(normalized, dataset_id + ".zip")
        return normalized

    def _ensure_remote_parent(self, remote: str) -> None:
        parent = remote.rsplit("/", 1)[0] if "/" in remote else ""
        if not parent:
            return
        try:
            self.provider.mkdir(parent)
        except FileExistsError:
            return
        except StorageError:
            if not self.provider.exists(parent):
                raise

    def _new_record(self, direction: str, dataset_id: str, remote: str) -> SyncRecord:
        return SyncRecord(
            schema=SYNC_SCHEMA,
            direction=direction,
            dataset_id=dataset_id,
            provider_id=self.provider_id,
            remote_path=remote,
            local_path="",
            bytes=0,
            sha256="",
            created_at=utc_now_iso(),
            status="ok",
            error="",
        )

    def _append(self, record: SyncRecord) -> None:
        try:
            self.log_path.parent.mkdir(parents=True, exist_ok=True)
            with self.log_path.open("a", encoding="utf-8") as handle:
                handle.write(json.dumps(record.to_dict(), ensure_ascii=False) + "\n")
        except OSError as exc:
            raise StorageError("写入云同步记录失败：%s（%s）" % (self.log_path, exc)) from exc

    @staticmethod
    def _safe_zip_name(remote_name: str) -> str:
        safe = re.sub(r"[^A-Za-z0-9._-]", "_", str(remote_name or "")).strip("._")
        if not safe:
            safe = "dataset.zip"
        if not safe.lower().endswith(".zip"):
            safe += ".zip"
        return safe
