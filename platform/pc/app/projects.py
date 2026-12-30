"""Local project store for imported SensorLab datasets."""

from __future__ import annotations

import hashlib
import json
import os
import shutil
from dataclasses import dataclass, asdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


@dataclass
class DatasetRecord:
    dataset_id: str
    kind: str
    source: str
    imported_at: str
    path: str
    file_count: int
    total_bytes: int
    manifest_schema: str = ""
    source_hash: str = ""
    notes: str = ""

    @classmethod
    def from_receipt(cls, path: Path) -> "DatasetRecord | None":
        receipt = path / "import_receipt.json"
        if not receipt.exists():
            return None
        try:
            data = json.loads(receipt.read_text(encoding="utf-8"))
        except Exception:
            return None
        return cls(
            dataset_id=str(data.get("dataset_id", path.name)),
            kind=str(data.get("kind", "unknown")),
            source=str(data.get("source", "unknown")),
            imported_at=str(data.get("imported_at", "")),
            path=str(path),
            file_count=int(data.get("file_count", 0)),
            total_bytes=int(data.get("total_bytes", 0)),
            manifest_schema=str(data.get("manifest_schema", "")),
            source_hash=str(data.get("source_hash", "")),
            notes=str(data.get("notes", "")),
        )


class ProjectStore:
    def __init__(self, root: str | Path):
        self.root = Path(root)
        self.datasets_dir = self.root / "datasets"
        self.datasets_dir.mkdir(parents=True, exist_ok=True)

    def dataset_path(self, dataset_id: str) -> Path:
        safe = "".join(ch for ch in dataset_id if ch.isalnum() or ch in "._-")
        if not safe:
            safe = "dataset"
        return self.datasets_dir / safe

    def list(self) -> list[DatasetRecord]:
        records: list[DatasetRecord] = []
        if not self.datasets_dir.exists():
            return records
        for path in sorted(self.datasets_dir.iterdir(), key=lambda item: item.stat().st_mtime, reverse=True):
            if path.is_dir():
                record = DatasetRecord.from_receipt(path)
                if record is not None:
                    records.append(record)
        return records

    def exists(self, dataset_id: str) -> bool:
        return self.dataset_path(dataset_id).exists()

    def finalize(self, staged: Path, dataset_id: str, kind: str, source: str, source_hash: str = "", manifest_schema: str = "", notes: str = "") -> DatasetRecord:
        target = self.dataset_path(dataset_id)
        if target.exists():
            raise FileExistsError("数据集已存在：" + dataset_id)
        files = [item for item in staged.rglob("*") if item.is_file() and item.name != "import_receipt.json"]
        entries = []
        total = 0
        for item in files:
            size = item.stat().st_size
            total += size
            entries.append({
                "path": item.relative_to(staged).as_posix(),
                "size": size,
                "sha256": sha256_file(item),
            })
        staged.mkdir(parents=True, exist_ok=True)
        receipt = {
            "schema": "sensorlab.import_receipt/v1",
            "dataset_id": dataset_id,
            "kind": kind,
            "source": source,
            "source_hash": source_hash,
            "imported_at": utc_now_iso(),
            "file_count": len(entries),
            "total_bytes": total,
            "manifest_schema": manifest_schema,
            "files": entries,
            "notes": notes,
        }
        (staged / "import_receipt.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2), encoding="utf-8")
        shutil.move(str(staged), str(target))
        return DatasetRecord(
            dataset_id=dataset_id,
            kind=kind,
            source=source,
            imported_at=receipt["imported_at"],
            path=str(target),
            file_count=len(entries),
            total_bytes=total,
            manifest_schema=manifest_schema,
            source_hash=source_hash,
            notes=notes,
        )

    def delete(self, dataset_id: str) -> bool:
        path = self.dataset_path(dataset_id)
        if path.exists():
            shutil.rmtree(path)
            return True
        return False


def detect_dataset(staged: Path) -> tuple[str, str, str]:
    """Return (dataset_id, kind, manifest_schema) by inspecting known manifests."""
    candidates = list(staged.rglob("capture_manifest.json")) + list(staged.rglob("session_manifest.json"))
    for manifest in candidates:
        try:
            data = json.loads(manifest.read_text(encoding="utf-8"))
        except Exception:
            continue
        schema = str(data.get("schema", ""))
        if manifest.name == "capture_manifest.json" or "calib_capture" in schema:
            dataset_id = str(data.get("dataset_id") or manifest.parent.name)
            return dataset_id, "calibration", schema
        if manifest.name == "session_manifest.json":
            dataset_id = str(data.get("session_id") or data.get("id") or manifest.parent.name)
            return dataset_id, "session", schema
    if staged.is_dir():
        return staged.name, "unknown", ""
    return "dataset", "unknown", ""
