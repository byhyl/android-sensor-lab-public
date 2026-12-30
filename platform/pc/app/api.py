"""Minimal HTTP client for the SensorLab platform API (stdlib only)."""

from __future__ import annotations

import json
import urllib.error
import urllib.request
from typing import Any


class ApiError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status
        self.message = message


class SensorLabApi:
    def __init__(self, base_url: str, timeout: float = 15.0):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.access_token: str | None = None

    def _request(self, method: str, path: str, body: dict | None = None) -> dict:
        data = None if body is None else json.dumps(body).encode("utf-8")
        req = urllib.request.Request(self.base_url + path, data=data, method=method)
        req.add_header("Content-Type", "application/json")
        if self.access_token:
            req.add_header("Authorization", "Bearer " + self.access_token)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            detail = raw
            try:
                detail = json.loads(raw).get("detail", raw)
            except Exception:
                pass
            raise ApiError(exc.code, str(detail)) from exc
        except urllib.error.URLError as exc:
            raise ApiError(0, "无法连接服务器：" + str(exc.reason)) from exc

    def send_registration_code(self, email: str) -> dict:
        return self._request("POST", "/v1/auth/register/email-code", {"email": email})

    def register(self, email: str, password: str, display_name: str = "", *, email_code: str) -> dict:
        return self._request("POST", "/v1/auth/register", {"email": email, "password": password, "display_name": display_name, "email_code": email_code})

    def login(self, email: str, password: str, device: dict) -> dict:
        return self._request("POST", "/v1/auth/login", {"email": email, "password": password, "device": device})

    def refresh(self, refresh_token: str) -> dict:
        return self._request("POST", "/v1/auth/refresh", {"refresh_token": refresh_token})

    def logout(self, refresh_token: str) -> dict:
        return self._request("POST", "/v1/auth/logout", {"refresh_token": refresh_token})

    def me(self) -> dict:
        return self._request("GET", "/v1/me")

    def devices(self) -> dict:
        return self._request("GET", "/v1/devices")

    def validate_license(self, device_id: int | None, platform: str = "pc", app_version: str = "0.1.0") -> dict:
        return self._request("POST", "/v1/license/validate", {"device_id": device_id, "platform": platform, "app_version": app_version})

    def change_password(self, old_password: str, new_password: str) -> dict:
        return self._request("POST", "/v1/auth/change-password", {"old_password": old_password, "new_password": new_password})

    def public_key(self) -> str:
        req = urllib.request.Request(self.base_url + "/v1/license/public-key")
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            return resp.read().decode("utf-8")
