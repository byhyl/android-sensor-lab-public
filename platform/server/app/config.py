"""Runtime configuration for the SensorLab account/license service.

All settings come from environment variables so the same code runs in dev
(SQLite, local files) and production (SQLite/PostgreSQL later, OSS for release
artifacts). No third-party config library is required.
"""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path


def _env(name: str, default: str) -> str:
    value = os.environ.get(name)
    return value if value not in (None, "") else default


@dataclass
class Settings:
    data_dir: Path = field(default_factory=lambda: Path(_env("SENSORLAB_DATA_DIR", "data")))
    db_path: Path = field(init=False)
    key_dir: Path = field(init=False)
    secret_path: Path = field(init=False)

    token_ttl_seconds: int = int(_env("SENSORLAB_ACCESS_TTL", "900"))
    refresh_ttl_days: int = int(_env("SENSORLAB_REFRESH_TTL_DAYS", "30"))
    entitlement_ttl_days: int = int(_env("SENSORLAB_ENTITLEMENT_TTL_DAYS", "7"))
    admin_bootstrap_email: str = _env("SENSORLAB_ADMIN_EMAIL", "")
    admin_bootstrap_password: str = _env("SENSORLAB_ADMIN_PASSWORD", "")
    rstao_public_key_pem: str = _env("SENSORLAB_RSTAO_PUBLIC_KEY", "")
    max_devices_default: int = int(_env("SENSORLAB_MAX_DEVICES", "3"))
    auth_rate_limit: int = int(_env("SENSORLAB_AUTH_RATE_LIMIT", "20"))
    auth_rate_window_seconds: int = int(_env("SENSORLAB_AUTH_RATE_WINDOW", "60"))

    def __post_init__(self) -> None:
        self.data_dir = Path(self.data_dir)
        if not self.data_dir.is_absolute():
            self.data_dir = Path(__file__).resolve().parent.parent / self.data_dir
        self.db_path = self.data_dir / "sensorlab.db"
        self.key_dir = self.data_dir / "keys"
        self.secret_path = self.data_dir / "server_secret.bin"
        for p in (self.data_dir, self.key_dir):
            p.mkdir(parents=True, exist_ok=True)
