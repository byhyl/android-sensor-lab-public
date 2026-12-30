"""Pydantic request/response models (FastAPI)."""

from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, Field


class DeviceInfo(BaseModel):
    name: str = ""
    platform: str = "pc"
    fingerprint_hash: str = ""


class RegisterRequest(BaseModel):
    email: str
    password: str
    display_name: str = ""
    consent_version: str = ""
    email_code: str = Field(default="", max_length=6)


class LoginRequest(BaseModel):
    email: str
    password: str
    device: DeviceInfo | None = None


class RefreshRequest(BaseModel):
    refresh_token: str


class LogoutRequest(BaseModel):
    refresh_token: str


class ChangePasswordRequest(BaseModel):
    old_password: str
    new_password: str


class DeviceRegisterRequest(BaseModel):
    device: DeviceInfo


class LicenseValidateRequest(BaseModel):
    device_id: int | None = None
    platform: str = "pc"
    app_version: str = ""


class GrantRequest(BaseModel):
    replace: bool = False
    plan: str = Field(default="standard")
    features: list[str] = Field(default_factory=list)
    expires_at: str | None = None
    note: str = ""


class RevokeRequest(BaseModel):
    reason: str = ""


class LegacyRedeemRequest(BaseModel):
    kind: Literal["activation_code", "license_key"]
    secret: str
    email: str
    password: str
    display_name: str = ""


class UpdatePublishRequest(BaseModel):
    platform: str = "windows"
    channel: str = "stable"
    version: str
    url: str
    sha256: str
    notes: str = ""


class ImportRstaoRequest(BaseModel):
    path: str


class CreateUserRequest(BaseModel):
    email: str
    password: str
    display_name: str = ""
    role: str = "user"


class SetDisabledRequest(BaseModel):
    disabled: bool
    reason: str = ""


class SetRoleRequest(BaseModel):
    role: str


class ResetPasswordRequest(BaseModel):
    new_password: str
