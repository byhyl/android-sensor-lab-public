"""Login session, device identity and entitlement cache for the PC client."""

from __future__ import annotations

import hashlib
import json
import os
import platform
import socket
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .api import ApiError, SensorLabApi
from .build_info import VERSION
from .config import AppConfig, config_dir
from .entitlement import EntitlementError, verify_entitlement


def device_identity() -> dict:
    raw = "|".join(
        [
            platform.node(),
            platform.system(),
            platform.machine(),
            str(uuid.getnode()),
            os.environ.get("USERNAME", ""),
        ]
    )
    fingerprint = hashlib.sha256(raw.encode("utf-8")).hexdigest()
    return {
        "name": socket.gethostname()[:80],
        "platform": "pc",
        "fingerprint_hash": fingerprint,
    }


def _state_path() -> Path:
    return config_dir() / "session.json"


@dataclass
class Session:
    api: SensorLabApi
    config: AppConfig
    access_token: str | None = None
    refresh_token: str | None = None
    user: dict[str, Any] = field(default_factory=dict)
    device_id: int | None = None
    entitlement_token: str | None = None
    entitlement_payload: dict[str, Any] = field(default_factory=dict)
    public_key_pem: str = ""

    def save(self) -> None:
        data = {
            "api_base": self.config.api_base,
            "access_token": self.access_token,
            "refresh_token": self.refresh_token,
            "user": self.user,
            "device_id": self.device_id,
            "entitlement_token": self.entitlement_token,
            "public_key_file": self.config.public_key_file,
        }
        _state_path().write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    def clear(self) -> None:
        self.access_token = None
        self.refresh_token = None
        self.user = {}
        self.device_id = None
        self.entitlement_token = None
        self.entitlement_payload = {}
        self.api.access_token = None
        try:
            _state_path().unlink(missing_ok=True)
        except Exception:
            pass

    def login(self, email: str, password: str) -> dict:
        response = self.api.login(email, password, device_identity())
        self._apply_login(response)
        return response

    def register(self, email: str, password: str, display_name: str = "", *, email_code: str) -> dict:
        self.api.register(email, password, display_name, email_code=email_code)
        return self.login(email, password)

    def _apply_login(self, response: dict) -> None:
        tokens = response.get("tokens", {})
        self.access_token = tokens.get("access_token")
        self.refresh_token = tokens.get("refresh_token")
        self.api.access_token = self.access_token
        self.user = response.get("user", {})
        self.device_id = response.get("device_id")
        self.save()

    def refresh(self) -> bool:
        if not self.refresh_token:
            return False
        try:
            response = self.api.refresh(self.refresh_token)
        except ApiError:
            return False
        tokens = response.get("tokens", {})
        self.access_token = tokens.get("access_token")
        self.refresh_token = tokens.get("refresh_token")
        self.api.access_token = self.access_token
        self.user = response.get("user", self.user)
        self.device_id = response.get("device_id", self.device_id)
        self.save()
        return True

    def restore(self) -> bool:
        path = _state_path()
        if not path.exists():
            return False
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            return False
        self.access_token = data.get("access_token")
        self.refresh_token = data.get("refresh_token")
        self.api.access_token = self.access_token
        self.user = data.get("user", {})
        self.device_id = data.get("device_id")
        self.entitlement_token = data.get("entitlement_token")
        return bool(self.refresh_token)

    def me(self) -> dict:
        try:
            return self.api.me()
        except ApiError as exc:
            if exc.status == 401 and self.refresh():
                return self.api.me()
            raise

    def validate_license(self) -> dict:
        response = self.api.validate_license(self.device_id, app_version=VERSION)
        self.entitlement_token = response.get("entitlement")
        if self.entitlement_token:
            if not self.public_key_pem:
                self.public_key_pem = self._resolve_public_key()
            try:
                self.entitlement_payload = verify_entitlement(self.entitlement_token, self.public_key_pem)
            except EntitlementError:
                self.entitlement_payload = {}
        self.save()
        return response

    def _resolve_public_key(self) -> str:
        if self.config.public_key_file and Path(self.config.public_key_file).exists():
            return Path(self.config.public_key_file).read_text(encoding="ascii")
        cache = config_dir() / "entitlement_public.pem"
        if cache.exists():
            pem = cache.read_text(encoding="ascii")
        else:
            pem = self.api.public_key()
            cache.write_text(pem, encoding="utf-8")
        self.config.public_key_file = str(cache)
        self.config.save()
        return pem

    def change_password(self, old_password: str, new_password: str) -> None:
        self.api.change_password(old_password, new_password)
        # Server revokes refresh tokens after a password change; require re-login.
        self.clear()

    def logout(self) -> None:
        if self.refresh_token:
            try:
                self.api.logout(self.refresh_token)
            except ApiError:
                pass
        self.clear()
