"""PC 测试共享辅助（基于 workdir fixture；沙箱 TEMP 不可写）。"""

from __future__ import annotations

import json
import zipfile
from pathlib import Path

ACCEL_CSV = "timestamp_ns,v0,v1,v2\n1,0.1,0.2,9.8\n2,0.1,0.2,9.8\n"


def make_session_zip(path: Path, session_id: str = "S_TEST_001") -> Path:
    """构造一个最小会话 ZIP（session_manifest + IMU CSV + 质量报告）。"""
    payloads = {
        session_id + "/session_manifest.json": json.dumps(
            {"schema": "sensorlab.session/v1", "session_id": session_id, "created_utc_millis": 1},
            ensure_ascii=False,
        ),
        session_id + "/imu/accel.csv": ACCEL_CSV,
        session_id + "/quality/quality_report.json": json.dumps({"schema": "sensorlab.quality/v1"}),
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, text in payloads.items():
            archive.writestr(name, text)
    return path


def write_session_dataset(directory: Path, session_id: str = "S_ADB_001") -> Path:
    """在 directory 下写一个最小会话目录，供假 ADB pull 使用。"""
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "session_manifest.json").write_text(
        json.dumps({"schema": "sensorlab.session/v1", "session_id": session_id}, ensure_ascii=False),
        encoding="utf-8",
    )
    imu = directory / "imu"
    imu.mkdir(exist_ok=True)
    (imu / "accel.csv").write_text("timestamp_ns,v0\n1,0.1\n", encoding="utf-8")
    return directory
