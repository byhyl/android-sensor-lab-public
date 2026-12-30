"""Workspace 运行记录（run）存储。

目录结构与 ProjectStore（pc/app/projects.py）同根：

~~~text
project/
  datasets/<dataset_id>/      # 原始数据 + import_receipt.json（ProjectStore 负责）
  runs/<run_id>/              # run.json + outputs/（本模块负责）
~~~

run.json schema 为 sensorlab.run/v1，记录插件、输入数据集与来源哈希、参数、
开始/结束时间、状态、输出文件（相对路径 + size + sha256）以及工具版本。
"""

from __future__ import annotations

import json
import os
import platform
import sys
import uuid
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from ..projects import DatasetRecord, sha256_file, utc_now_iso

__all__ = [
    "FINISHED_STATUSES",
    "PC_VERSION",
    "RUN_SCHEMA",
    "STATUS_CANCELLED",
    "STATUS_FAILED",
    "STATUS_RUNNING",
    "STATUS_SUCCEEDED",
    "RunRecord",
    "RunStore",
    "collect_tool_versions",
]

RUN_SCHEMA = "sensorlab.run/v1"
PC_VERSION = "0.1"

STATUS_RUNNING = "running"
STATUS_SUCCEEDED = "succeeded"
STATUS_FAILED = "failed"
STATUS_CANCELLED = "cancelled"
FINISHED_STATUSES = frozenset({STATUS_SUCCEEDED, STATUS_FAILED, STATUS_CANCELLED})


def collect_tool_versions() -> dict[str, str]:
    """记录可追溯的运行时版本；后续可加入算法/外部 CLI 的版本。"""
    return {
        "sensorlab_pc": PC_VERSION,
        "python": platform.python_version(),
        "python_implementation": platform.python_implementation(),
        "platform": sys.platform,
    }


def _parse_iso(value: str) -> datetime | None:
    if not value:
        return None
    try:
        return datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    except ValueError:
        return None


def _check_run_id(run_id: str) -> str:
    text = str(run_id or "").strip()
    if not text:
        raise ValueError("run_id 不能为空")
    if "/" in text or "\\" in text or ":" in text or text in (".", ".."):
        raise ValueError("非法运行 ID：%r" % (run_id,))
    if any(not (ch.isalnum() or ch in "._-") for ch in text):
        raise ValueError("运行 ID 仅允许字母/数字/._-：%r" % (run_id,))
    return text


def _write_json(path: Path, data: Mapping[str, Any]) -> None:
    """先写 .tmp 再原子替换，避免中断留下半个 run.json。"""
    tmp = path.with_name(path.name + ".tmp")
    try:
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, path)
    finally:
        if tmp.exists():
            try:
                tmp.unlink()
            except OSError:
                pass


def _collect_outputs(run_dir: Path, outputs: Sequence[str | Path] | None = None) -> list[dict[str, Any]]:
    """收集输出文件清单（相对 run_dir 的路径 + size + sha256）。"""
    if outputs is None:
        root = run_dir / "outputs"
        relative: list[Path] = []
        if root.exists():
            relative = [path.relative_to(run_dir) for path in root.rglob("*") if path.is_file()]
    else:
        relative = []
        for raw in outputs:
            path = Path(raw)
            if not path.is_absolute():
                path = run_dir / path
            resolved = path.resolve()
            try:
                relative.append(resolved.relative_to(run_dir.resolve()))
            except ValueError as exc:
                raise ValueError("输出文件必须位于运行目录内：%s" % (raw,)) from exc
            if not resolved.is_file():
                raise FileNotFoundError("输出文件不存在：%s" % (raw,))
    entries: list[dict[str, Any]] = []
    for rel in sorted(set(relative), key=lambda item: item.as_posix()):
        absolute = run_dir / rel
        if not absolute.is_file():
            continue
        entries.append({
            "path": rel.as_posix(),
            "size": absolute.stat().st_size,
            "sha256": sha256_file(absolute),
        })
    return entries


@dataclass
class RunRecord:
    """一条运行记录；load 后修改字段不会自动落盘，需调用 RunStore.finish。"""

    run_id: str
    plugin_id: str = ""
    plugin_name: str = ""
    plugin_version: str = ""
    status: str = STATUS_RUNNING
    created_at: str = ""
    started_at: str = ""
    finished_at: str = ""
    duration_s: float = 0.0
    params: dict[str, Any] = field(default_factory=dict)
    dataset_id: str = ""
    dataset_kind: str = ""
    source_hash: str = ""
    outputs: list[dict[str, Any]] = field(default_factory=list)
    tool_versions: dict[str, str] = field(default_factory=dict)
    error: str = ""
    path: str = ""

    @property
    def finished(self) -> bool:
        return self.status in FINISHED_STATUSES

    @property
    def ok(self) -> bool:
        return self.status == STATUS_SUCCEEDED

    @property
    def run_dir(self) -> Path:
        return Path(self.path)

    def output_paths(self) -> list[Path]:
        return [self.run_dir / str(entry.get("path", "")) for entry in self.outputs if entry.get("path")]

    def to_dict(self) -> dict[str, Any]:
        return {
            "schema": RUN_SCHEMA,
            "run_id": self.run_id,
            "plugin_id": self.plugin_id,
            "plugin_name": self.plugin_name,
            "plugin_version": self.plugin_version,
            "status": self.status,
            "created_at": self.created_at,
            "started_at": self.started_at,
            "finished_at": self.finished_at,
            "duration_s": self.duration_s,
            "params": dict(self.params),
            "input": {
                "dataset_id": self.dataset_id,
                "kind": self.dataset_kind,
                "source_hash": self.source_hash,
            },
            "outputs": [dict(item) for item in self.outputs],
            "tool_versions": dict(self.tool_versions),
            "error": self.error,
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any], run_dir: str | Path | None = None) -> "RunRecord":
        input_info = data.get("input") or {}
        if not isinstance(input_info, Mapping):
            input_info = {}
        outputs: list[dict[str, Any]] = []
        for item in data.get("outputs") or []:
            if isinstance(item, Mapping):
                outputs.append({
                    "path": str(item.get("path", "")),
                    "size": int(item.get("size") or 0),
                    "sha256": str(item.get("sha256", "")),
                })
        return cls(
            run_id=str(data.get("run_id", "")),
            plugin_id=str(data.get("plugin_id", "")),
            plugin_name=str(data.get("plugin_name", "")),
            plugin_version=str(data.get("plugin_version", "")),
            status=str(data.get("status", STATUS_RUNNING)),
            created_at=str(data.get("created_at", "")),
            started_at=str(data.get("started_at", "")),
            finished_at=str(data.get("finished_at", "")),
            duration_s=float(data.get("duration_s") or 0.0),
            params=dict(data.get("params") or {}),
            dataset_id=str(input_info.get("dataset_id", "")),
            dataset_kind=str(input_info.get("kind", "")),
            source_hash=str(input_info.get("source_hash", "")),
            outputs=outputs,
            tool_versions={str(key): str(value) for key, value in (data.get("tool_versions") or {}).items()},
            error=str(data.get("error", "")),
            path=str(run_dir) if run_dir is not None else "",
        )


class RunStore:
    """管理 <root>/runs/<run_id>/ 的创建、完成、列举与读取。"""

    def __init__(self, root: str | Path):
        self.root = Path(root)
        self.runs_dir = self.root / "runs"
        self.runs_dir.mkdir(parents=True, exist_ok=True)

    # -- 路径 -------------------------------------------------------------
    def run_path(self, run_id: str) -> Path:
        return self.runs_dir / _check_run_id(run_id)

    def exists(self, run_id: str) -> bool:
        try:
            return (self.run_path(run_id) / "run.json").exists()
        except ValueError:
            return False

    # -- 创建/完成 --------------------------------------------------------
    def create(
        self,
        plugin_id: str,
        *,
        plugin_name: str = "",
        plugin_version: str = "",
        params: Mapping[str, Any] | None = None,
        dataset: DatasetRecord | None = None,
        dataset_id: str = "",
        dataset_kind: str = "",
        source_hash: str = "",
        run_id: str | None = None,
        tool_versions: Mapping[str, str] | None = None,
    ) -> RunRecord:
        """创建运行目录与初始 run.json（status=running，started_at=now）。"""
        plugin_id = str(plugin_id or "").strip()
        if not plugin_id:
            raise ValueError("plugin_id 不能为空")
        if dataset is not None:
            dataset_id = dataset_id or dataset.dataset_id
            dataset_kind = dataset_kind or dataset.kind
            source_hash = source_hash or dataset.source_hash
        candidate = _check_run_id(run_id) if run_id is not None else self._new_run_id()
        run_dir = self.run_path(candidate)
        if run_dir.exists():
            raise FileExistsError("运行记录已存在：" + candidate)
        (run_dir / "outputs").mkdir(parents=True, exist_ok=True)
        now = utc_now_iso()
        versions = collect_tool_versions()
        if tool_versions:
            versions.update({str(key): str(value) for key, value in tool_versions.items()})
        record = RunRecord(
            run_id=candidate,
            plugin_id=plugin_id,
            plugin_name=str(plugin_name or plugin_id),
            plugin_version=str(plugin_version),
            status=STATUS_RUNNING,
            created_at=now,
            started_at=now,
            params=dict(params or {}),
            dataset_id=str(dataset_id),
            dataset_kind=str(dataset_kind),
            source_hash=str(source_hash),
            tool_versions=versions,
            path=str(run_dir),
        )
        _write_json(run_dir / "run.json", record.to_dict())
        return record

    def finish(
        self,
        run: RunRecord | str,
        status: str = STATUS_SUCCEEDED,
        *,
        error: str = "",
        outputs: Sequence[str | Path] | None = None,
    ) -> RunRecord:
        """写入结束状态；outputs=None 时自动扫描 run_dir/outputs/ 计算哈希。"""
        if status not in FINISHED_STATUSES:
            raise ValueError("finish 状态必须是 succeeded/failed/cancelled：%r" % (status,))
        record = self.load(run) if isinstance(run, str) else run
        run_dir = self.run_path(record.run_id)
        if not (run_dir / "run.json").exists():
            raise FileNotFoundError("运行记录不存在：" + record.run_id)
        record.outputs = _collect_outputs(run_dir, outputs)
        record.status = status
        record.error = str(error) if status != STATUS_SUCCEEDED else ""
        record.finished_at = utc_now_iso()
        started = _parse_iso(record.started_at or record.created_at)
        finished = _parse_iso(record.finished_at)
        if started is not None and finished is not None:
            record.duration_s = round(max(0.0, (finished - started).total_seconds()), 3)
        else:
            record.duration_s = 0.0
        record.path = str(run_dir)
        _write_json(run_dir / "run.json", record.to_dict())
        return record

    # -- 读取 -------------------------------------------------------------
    def load(self, run_id: str) -> RunRecord:
        run_dir = self.run_path(run_id)
        manifest = run_dir / "run.json"
        if not manifest.exists():
            raise FileNotFoundError("运行记录不存在：%s" % (run_id,))
        try:
            data = json.loads(manifest.read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            raise ValueError("run.json 无法解析：%s" % manifest) from exc
        schema = str(data.get("schema", ""))
        if schema != RUN_SCHEMA:
            raise ValueError("不兼容的 run schema：%r（需要 %s）" % (schema, RUN_SCHEMA))
        record = RunRecord.from_dict(data, run_dir=run_dir)
        record.run_id = record.run_id or run_dir.name
        return record

    def list(self) -> list[RunRecord]:
        records: list[RunRecord] = []
        if not self.runs_dir.exists():
            return records
        for entry in self.runs_dir.iterdir():
            if not entry.is_dir() or not (entry / "run.json").exists():
                continue
            try:
                records.append(self.load(entry.name))
            except (OSError, ValueError):
                continue
        records.sort(key=lambda item: (item.created_at, item.run_id), reverse=True)
        return records

    # -- 内部 -------------------------------------------------------------
    def _new_run_id(self) -> str:
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        for _ in range(8):
            candidate = stamp + "_" + uuid.uuid4().hex[:8]
            if not (self.runs_dir / candidate).exists():
                return candidate
        return stamp + "_" + uuid.uuid4().hex
