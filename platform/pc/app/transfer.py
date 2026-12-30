"""Dataset transfer: ADB (A) and ZIP import (C)."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import tempfile
import uuid
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Iterable

from .projects import ProjectStore, DatasetRecord, detect_dataset

APP_FILES = "/sdcard/Android/data/com.sensorlab.android/files"
SESSIONS_REMOTE = APP_FILES + "/sessions"
CALIB_REMOTE = APP_FILES + "/calibration"


class TransferError(RuntimeError):
    pass


@dataclass
class RemoteDataset:
    dataset_id: str
    kind: str
    remote_path: str
    size_bytes: int = 0
    modified: str = ""

    @property
    def label(self) -> str:
        kind = "标定" if self.kind == "calibration" else "会话"
        size = ""
        if self.size_bytes > 0:
            size = " · %.1f MB" % (self.size_bytes / 1e6)
        return "%s · %s%s" % (kind, self.dataset_id, size)


class AdbClient:
    def __init__(self, adb_path: str | None = None):
        self.adb_path = adb_path or os.environ.get("ADB") or "adb"

    def _run(self, args: list[str], timeout: int = 30) -> str:
        try:
            result = subprocess.run(
                [self.adb_path] + args,
                capture_output=True,
                text=True,
                timeout=timeout,
                encoding="utf-8",
                errors="replace",
            )
        except FileNotFoundError as exc:
            raise TransferError("未找到 adb，请安装 Android platform-tools 或设置环境变量 ADB") from exc
        except subprocess.TimeoutExpired as exc:
            raise TransferError("adb 命令超时") from exc
        if result.returncode != 0:
            raise TransferError((result.stderr or result.stdout or "adb 命令失败").strip())
        return result.stdout

    def devices(self) -> list[dict]:
        out = self._run(["devices", "-l"])
        devices = []
        for line in out.splitlines()[1:]:
            line = line.strip()
            if not line:
                continue
            parts = line.split()
            serial = parts[0]
            state = parts[1] if len(parts) > 1 else "unknown"
            devices.append({"serial": serial, "state": state, "line": line})
        return devices

    def list_remote(self, serial: str | None = None) -> list[RemoteDataset]:
        prefix = ["-s", serial] if serial else []
        datasets: list[RemoteDataset] = []
        for remote, kind in ((SESSIONS_REMOTE, "session"), (CALIB_REMOTE, "calibration")):
            try:
                out = self._run(prefix + ["shell", "ls", remote])
            except TransferError:
                continue
            for name in out.splitlines():
                name = name.strip()
                if not name:
                    continue
                remote_path = remote + "/" + name
                size = 0
                modified = ""
                try:
                    stat = self._run(prefix + ["shell", "du", "-sk", remote_path])
                    first = stat.split()
                    if first and first[0].isdigit():
                        size = int(first[0]) * 1024
                except TransferError:
                    pass
                datasets.append(RemoteDataset(dataset_id=name, kind=kind, remote_path=remote_path, size_bytes=size, modified=modified))
        return datasets

    def pull(self, remote_path: str, destination: Path, serial: str | None = None) -> None:
        prefix = ["-s", serial] if serial else []
        destination.parent.mkdir(parents=True, exist_ok=True)
        self._run(prefix + ["pull", remote_path, str(destination)], timeout=1800)


def import_zip(store: ProjectStore, zip_path: str | Path) -> DatasetRecord:
    zip_path = Path(zip_path)
    if not zip_path.exists():
        raise TransferError("ZIP 文件不存在：" + str(zip_path))
    stage_root = store.root / ("_staging_import_" + uuid.uuid4().hex)
    stage_root.mkdir(parents=True, exist_ok=True)
    try:
        with zipfile.ZipFile(zip_path) as archive:
            names = archive.namelist()
            if not names:
                raise TransferError("ZIP 为空")
            for name in names:
                normalized = name.replace("\\", "/")
                if normalized.startswith("/") or ".." in normalized.split("/"):
                    raise TransferError("ZIP 包含不安全路径：" + name)
            archive.extractall(stage_root)
        dataset_id, kind, schema = detect_dataset(stage_root)
        if kind == "unknown":
            raise TransferError("无法识别数据集类型：缺少 session_manifest.json 或 capture_manifest.json")
        if store.exists(dataset_id):
            raise FileExistsError("数据集已存在：" + dataset_id)
        source_hash = ""
        try:
            import hashlib

            source_hash = hashlib.sha256(zip_path.read_bytes()).hexdigest()
        except Exception:
            pass
        return store.finalize(stage_root, dataset_id, kind, "zip:" + zip_path.name, source_hash=source_hash, manifest_schema=schema)
    finally:
        shutil.rmtree(stage_root, ignore_errors=True)


def import_remote(
    store: ProjectStore,
    adb: AdbClient,
    dataset: RemoteDataset,
    serial: str | None = None,
    progress: Callable[[str], None] | None = None,
) -> DatasetRecord:
    stage_root = store.root / ("_staging_adb_" + uuid.uuid4().hex)
    stage_root.mkdir(parents=True, exist_ok=True)
    try:
        if progress:
            progress("正在拉取 %s ..." % dataset.dataset_id)
        adb.pull(dataset.remote_path, stage_root / dataset.dataset_id, serial=serial)
        root = stage_root / dataset.dataset_id
        if not root.exists():
            raise TransferError("adb pull 未生成数据集目录")
        dataset_id, kind, schema = detect_dataset(root)
        if kind == "unknown":
            kind = dataset.kind
        if store.exists(dataset_id):
            raise FileExistsError("数据集已存在：" + dataset_id)
        if progress:
            progress("正在校验 %s ..." % dataset_id)
        return store.finalize(
            root,
            dataset_id,
            kind,
            "adb:" + dataset.remote_path,
            manifest_schema=schema,
            notes="来源设备目录：" + dataset.remote_path,
        )
    finally:
        shutil.rmtree(stage_root, ignore_errors=True)
