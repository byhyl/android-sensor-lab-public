"""PC client configuration (no external dependencies)."""

from __future__ import annotations

import json
import os
from dataclasses import dataclass, asdict
from pathlib import Path

from .build_info import API_BASE

LEGACY_PRODUCTION_API = "https://legacy.example.invalid"
PRODUCTION_API = "https://api.example.invalid"


def config_dir() -> Path:
    # SENSORLAB_PC_HOME allows portable/test installs to keep state inside a
    # writable folder; normal installs use %APPDATA%/SensorLabPC.
    override = os.environ.get("SENSORLAB_PC_HOME")
    if override:
        path = Path(override)
    else:
        base = os.environ.get("APPDATA") or str(Path.home())
        path = Path(base) / "SensorLabPC"
    path.mkdir(parents=True, exist_ok=True)
    return path


@dataclass
class AppConfig:
    api_base: str = API_BASE
    public_key_file: str = ""
    project_root: str = ""
    theme: str = "light"
    api_domain_migration_done: bool = False

    @property
    def path(self) -> Path:
        return config_dir() / "config.json"

    @classmethod
    def load(cls) -> "AppConfig":
        path = config_dir() / "config.json"
        if path.exists():
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
                api_base = str(data.get("api_base") or API_BASE)
                migrated = data.get("api_domain_migration_done") is True
                if API_BASE == PRODUCTION_API and not migrated:
                    if api_base.strip().rstrip("/") == LEGACY_PRODUCTION_API:
                        api_base = PRODUCTION_API
                    migrated = True
                return cls(
                    api_base=api_base,
                    api_domain_migration_done=migrated,
                    public_key_file=str(data.get("public_key_file") or ""),
                    project_root=str(data.get("project_root") or ""),
                    theme="dark" if data.get("theme") == "dark" else "light",
                )
            except Exception:
                pass
        return cls(api_domain_migration_done=API_BASE == PRODUCTION_API)

    def save(self) -> None:
        self.path.write_text(json.dumps(asdict(self), ensure_ascii=False, indent=2), encoding="utf-8")
