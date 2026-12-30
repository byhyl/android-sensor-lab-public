"""内置质量摘要插件。

只做 PC 侧文件清单与 CSV 行数统计（带行数上限），不复制 Android 端质量算法。
产出 runs/<run_id>/outputs/quality_summary.json，schema=sensorlab.quality_summary/v1。
"""

from __future__ import annotations

import json
import platform
from pathlib import Path
from typing import Any, Callable

from ...core.tasks import RunContext, TaskResult
from ...projects import DatasetRecord, utc_now_iso
from ..plugin import BaseProcessingPlugin

QUALITY_SUMMARY_SCHEMA = "sensorlab.quality_summary/v1"
DEFAULT_ROW_LIMIT = 100_000
MAX_ROW_LIMIT = 5_000_000
MAX_COLUMNS = 64
MANIFEST_NAMES = ("session_manifest.json", "capture_manifest.json")

__all__ = [
    "DEFAULT_ROW_LIMIT",
    "MAX_ROW_LIMIT",
    "QUALITY_SUMMARY_SCHEMA",
    "QualityPlugin",
    "count_csv",
    "find_manifest",
]


def find_manifest(dataset_root: Path) -> tuple[Path | None, dict[str, Any]]:
    """在数据集目录中查找 session_manifest / capture_manifest。"""
    for name in MANIFEST_NAMES:
        for path in sorted(dataset_root.rglob(name)):
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            if isinstance(data, dict):
                return path, data
    return None, {}


def count_csv(path: Path, row_limit: int, cancel_check: Callable[[], None] | None = None) -> dict[str, Any]:
    """只读表头并逐行计数，最多 row_limit 行；不把整表载入内存。"""
    with path.open("r", encoding="utf-8", errors="replace") as handle:
        header = handle.readline().rstrip("\r\n")
        columns = [item.strip() for item in header.split(",")] if header else []
        columns = [item[:256] for item in columns[:MAX_COLUMNS]]
        rows = 0
        truncated = False
        for line in handle:
            if not line.strip():
                continue
            rows += 1
            if cancel_check is not None and rows % 1000 == 0:
                cancel_check()
            if rows >= row_limit:
                for extra in handle:
                    if extra.strip():
                        truncated = True
                        break
                break
    return {"rows": rows, "columns": columns, "truncated": truncated}


class QualityPlugin(BaseProcessingPlugin):
    """生成数据集质量摘要（文件清单/CSV 行数/字节数），供浏览与运行历史查看。"""

    plugin_id = "builtin.quality"
    name = "质量摘要"
    version = "1.0.0"
    input_kinds = frozenset({"session", "calibration"})
    output_kinds = frozenset({"quality_summary"})

    def default_params(self) -> dict[str, Any]:
        return {"row_limit": DEFAULT_ROW_LIMIT}

    def validate(self, dataset: DatasetRecord | None, params: dict[str, Any]) -> list[str]:
        errors = super().validate(dataset, params)
        if dataset is not None and dataset.path and not Path(dataset.path).is_dir():
            errors.append("数据集目录不存在：" + str(dataset.path))
        if isinstance(params, dict):
            row_limit = params.get("row_limit", DEFAULT_ROW_LIMIT)
            if isinstance(row_limit, bool) or not isinstance(row_limit, int) or row_limit <= 0:
                errors.append("row_limit 必须是正整数")
            elif row_limit > MAX_ROW_LIMIT:
                errors.append("row_limit 超过上限 %d" % MAX_ROW_LIMIT)
        return errors

    def run(self, ctx: RunContext, dataset: DatasetRecord, params: dict[str, Any]) -> TaskResult:
        row_limit = int(params.get("row_limit") or DEFAULT_ROW_LIMIT)
        dataset_root = Path(dataset.path)
        manifest_path, manifest = find_manifest(dataset_root) if dataset_root.is_dir() else (None, {})
        content_root = manifest_path.parent if manifest_path is not None else dataset_root
        files = sorted(
            (path for path in content_root.rglob("*") if path.is_file() and path.name != "import_receipt.json"),
            key=lambda path: path.as_posix(),
        )
        total_bytes = sum(path.stat().st_size for path in files)
        streams: list[dict[str, Any]] = []
        total_rows = 0
        total = max(1, len(files))
        for index, path in enumerate(files, start=1):
            ctx.check_cancelled()
            ctx.report_progress(min(99.0, (index - 1) * 100.0 / total), "正在统计：" + path.name)
            try:
                relative = path.relative_to(dataset_root).as_posix()
            except ValueError:
                relative = path.name
            if path.suffix.lower() != ".csv":
                continue
            entry: dict[str, Any] = {"path": relative, "size": path.stat().st_size, "rows": 0, "columns": [], "truncated": False, "error": ""}
            try:
                entry.update(count_csv(path, row_limit, cancel_check=ctx.check_cancelled))
            except OSError as exc:
                entry["error"] = str(exc)
            streams.append(entry)
            total_rows += int(entry.get("rows") or 0)
        root_rel = "."
        if manifest_path is not None:
            try:
                root_rel = manifest_path.parent.relative_to(dataset_root).as_posix() or "."
            except ValueError:
                root_rel = "."
        profile = manifest.get("profile")
        if not isinstance(profile, dict) and manifest.get("profile_id"):
            profile = {
                "id": manifest.get("profile_id"),
                "name": manifest.get("profile_name"),
                "schema": manifest.get("profile_schema"),
            }
        summary = {
            "schema": QUALITY_SUMMARY_SCHEMA,
            "generated_at": utc_now_iso(),
            "dataset": {
                "dataset_id": dataset.dataset_id,
                "kind": dataset.kind,
                "source": dataset.source,
                "source_hash": dataset.source_hash,
                "root": root_rel,
            },
            "manifest_schema": str(manifest.get("schema") or dataset.manifest_schema or ""),
            "profile": profile,
            "files": {"count": len(files), "bytes": total_bytes},
            "streams": streams,
            "limits": {"row_limit": row_limit, "max_row_limit": MAX_ROW_LIMIT},
            "plugin": {"plugin_id": self.plugin_id, "name": self.name, "version": self.version},
            "tool_versions": {"python": platform.python_version(), "platform": platform.system().lower()},
        }
        output = ctx.output_path("quality_summary.json")
        output.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
        ctx.report_progress(100.0, "质量摘要完成")
        return TaskResult.success(
            message="质量摘要完成",
            outputs=[ctx.relative_path(output)],
            metrics={"files": len(files), "bytes": total_bytes, "streams": len(streams), "rows": total_rows},
        )
