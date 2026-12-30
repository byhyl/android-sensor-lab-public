"""IO 数据源统一接口。

把现有 pc/app/transfer.py 中的 ZIP 导入与 ADB 拉取包装为统一的 DatasetSource：

* ZipSource：包装 import_zip，导入手机 SAF 导出的会话 ZIP；
* AdbSource：包装 AdbClient + import_remote，从 USB/ADB 设备拉取并入库；
* 两者都提供 list() / fetch() / receipt()，供后续数据集页与任务引擎按接口调用。

现有传输中心 UI 可继续直接调用 import_zip / import_remote，无需迁移。
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Protocol, runtime_checkable

from ..projects import DatasetRecord, ProjectStore
from ..transfer import AdbClient, RemoteDataset, TransferError, import_remote, import_zip

__all__ = [
    "AdbSource",
    "DatasetSource",
    "SourceItem",
    "ZipSource",
    "read_receipt",
]

# 与 transfer.py 的 progress 回调保持一致：(文本消息)
ProgressCallback = Callable[[str], None]


@dataclass(frozen=True)
class SourceItem:
    """数据源中的可导入条目；payload 为具体句柄（Path 或 RemoteDataset）。"""

    source_id: str
    item_id: str
    label: str
    payload: Any = field(default=None, repr=False, compare=False)


@runtime_checkable
class DatasetSource(Protocol):
    """统一数据源协议：列举 -> 导入 -> 读回执。"""

    source_id: str

    def list(self) -> list[SourceItem]: ...

    def fetch(self, item: SourceItem | None = None, progress: ProgressCallback | None = None) -> DatasetRecord: ...

    def receipt(self, dataset: str | DatasetRecord) -> dict[str, Any]: ...


def read_receipt(store: ProjectStore, dataset: str | DatasetRecord) -> dict[str, Any]:
    """读取已导入数据集目录下的 import_receipt.json。"""
    dataset_id = dataset.dataset_id if isinstance(dataset, DatasetRecord) else str(dataset)
    receipt_path = store.dataset_path(dataset_id) / "import_receipt.json"
    if not receipt_path.exists():
        raise FileNotFoundError("数据集缺少导入回执：" + str(receipt_path))
    return json.loads(receipt_path.read_text(encoding="utf-8"))


class ZipSource:
    """ZIP 数据源：包装 transfer.import_zip（A/C 中的 C 通道）。"""

    source_id = "zip"

    def __init__(self, store: ProjectStore, zip_path: str | Path | None = None):
        self.store = store
        self.zip_path = Path(zip_path) if zip_path is not None else None

    def list(self) -> list[SourceItem]:
        if self.zip_path is None or not self.zip_path.exists():
            return []
        return [SourceItem(
            source_id=self.source_id,
            item_id=self.zip_path.stem,
            label="ZIP · " + self.zip_path.name,
            payload=self.zip_path,
        )]

    def _coerce_path(self, item: SourceItem | str | Path | None) -> Path:
        raw: Any = item.payload if isinstance(item, SourceItem) else item
        if raw is None:
            raw = self.zip_path
        if raw is None:
            raise TransferError("未指定 ZIP 文件")
        if not isinstance(raw, (str, Path)):
            raise TransferError("ZIP 数据源只接受文件路径：" + repr(raw))
        return Path(raw)

    def fetch(self, item: SourceItem | str | Path | None = None, progress: ProgressCallback | None = None) -> DatasetRecord:
        zip_path = self._coerce_path(item)
        if progress:
            progress("正在导入 ZIP：" + zip_path.name)
        record = import_zip(self.store, zip_path)
        if progress:
            progress("ZIP 导入完成：" + record.dataset_id)
        return record

    def receipt(self, dataset: str | DatasetRecord) -> dict[str, Any]:
        return read_receipt(self.store, dataset)


class AdbSource:
    """ADB 数据源：包装 AdbClient.list_remote + transfer.import_remote（A 通道）。"""

    source_id = "adb"

    def __init__(self, store: ProjectStore, adb: AdbClient | None = None, serial: str | None = None):
        self.store = store
        self.adb = adb or AdbClient()
        self.serial = serial

    def list(self) -> list[SourceItem]:
        datasets = self.adb.list_remote(self.serial)
        return [
            SourceItem(
                source_id=self.source_id,
                item_id=dataset.dataset_id,
                label=dataset.label,
                payload=dataset,
            )
            for dataset in datasets
        ]

    def _coerce_remote(self, item: SourceItem | RemoteDataset | None) -> RemoteDataset:
        raw: Any = item.payload if isinstance(item, SourceItem) else item
        if not isinstance(raw, RemoteDataset):
            raise TransferError("请选择要导入的远程数据集")
        return raw

    def fetch(self, item: SourceItem | RemoteDataset | None = None, progress: ProgressCallback | None = None) -> DatasetRecord:
        dataset = self._coerce_remote(item)
        return import_remote(self.store, self.adb, dataset, serial=self.serial, progress=progress)

    def receipt(self, dataset: str | DatasetRecord) -> dict[str, Any]:
        return read_receipt(self.store, dataset)
