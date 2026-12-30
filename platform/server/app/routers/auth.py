"""Registration, login, refresh and logout endpoints."""

from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field

from .. import accounts, rate_limit, registration
from ..db import Database
from ..deps import get_current_user, get_db
from ..schemas import ChangePasswordRequest, LoginRequest, LogoutRequest, RefreshRequest, RegisterRequest
from ..security import hash_password, verify_password

router = APIRouter(prefix="/v1/auth", tags=["auth"])


class EmailCodeRequest(BaseModel):
    email: str = Field(max_length=254)


@router.post("/register/email-code")
def send_email_code(body: EmailCodeRequest, request: Request, db: Database = Depends(get_db)):
    email = registration.normalized_email(body.email)
    rate_limit.enforce(db, request, "registration-mail-ip", 10, 600)
    rate_limit.enforce(db, request, "registration-mail-email", 5, 3600, identity=email)
    registration.send_code(db, request.app.state.settings, email)
    return {"ok": True}


@router.post("/register")
def register(body: RegisterRequest, request: Request, db: Database = Depends(get_db)):
    settings = request.app.state.settings
    email = registration.normalized_email(body.email)
    rate_limit.enforce(db, request, "register", settings.auth_rate_limit, settings.auth_rate_window_seconds)
    rate_limit.enforce(db, request, "verify-email", 15, 600, identity=email)
    user = registration.register(db, settings, email, body.password, body.display_name, body.email_code)
    tokens = accounts.issue_tokens(db, settings, user, None)
    if tokens is None:
        raise HTTPException(401, "请重新登录")
    accounts.audit(db, int(user["id"]), "auth.register", int(user["id"]), {"email": user["email"]})
    return {"user": accounts.user_public(user), "tokens": tokens, "device_id": None}


class PasswordResetRequest(EmailCodeRequest):
    password: str = Field(max_length=256)
    email_code: str = Field(max_length=6)


@router.post("/password-reset/email-code")
def send_reset_code(body: EmailCodeRequest, request: Request, db: Database = Depends(get_db)):
    email = registration.normalized_email(body.email)
    rate_limit.enforce(db, request, "reset-mail-ip", 10, 600)
    rate_limit.enforce(db, request, "reset-mail-email", 5, 3600, identity=email)
    registration.send_code(db, request.app.state.settings, email, reset=True)
    return {"ok": True}


@router.post("/password-reset")
def reset_password(body: PasswordResetRequest, request: Request, db: Database = Depends(get_db)):
    email = registration.normalized_email(body.email)
    rate_limit.enforce(db, request, "reset-ip", 20, 60)
    rate_limit.enforce(db, request, "reset-email", 15, 600, identity=email)
    registration.reset_password(db, request.app.state.settings, email, body.password, body.email_code)
    return {"ok": True}


@router.post("/login")
def login(body: LoginRequest, request: Request, db: Database = Depends(get_db)):
    settings = request.app.state.settings
    email_key = accounts.normalize_email(body.email)[:120]
    rate_limit.enforce(db, request, "login:" + email_key, settings.auth_rate_limit, settings.auth_rate_window_seconds, detail="登录尝试过于频繁，请稍后再试")
    rate_limit.enforce(db, request, "login-ip", 60, 60)
    rate_limit.enforce(db, request, "login-email", 20, 60, identity=email_key)
    user = accounts.find_user_by_email(db, body.email)
    if user is None or not verify_password(body.password, user["password_hash"]):
        raise HTTPException(status_code=401, detail="邮箱或密码错误")
    if int(user["disabled"]) == 1:
        raise HTTPException(status_code=403, detail="账号已被禁用")
    device_id = None
    if body.device is not None:
        try:
            device_id = accounts.upsert_device(db, int(user["id"]), body.device)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
    tokens = accounts.issue_tokens(db, settings, user, device_id)
    if tokens is None:
        raise HTTPException(401, "邮箱或密码错误")
    accounts.audit(db, int(user["id"]), "auth.login", int(user["id"]), {"device_id": device_id})
    return {
        "user": accounts.user_public(user),
        "tokens": tokens,
        "device_id": device_id,
        "entitlement": accounts.entitlement_summary(db, int(user["id"])),
    }


@router.post("/refresh")
def refresh(body: RefreshRequest, request: Request, db: Database = Depends(get_db)):
    rotated = accounts.rotate_refresh(db, request.app.state.settings, body.refresh_token)
    if rotated is None:
        raise HTTPException(status_code=401, detail="刷新令牌无效或已过期")
    return {"tokens": rotated["tokens"], "user": rotated["user"], "device_id": rotated["device_id"]}


@router.post("/logout")
def logout(body: LogoutRequest, db: Database = Depends(get_db)):
    accounts.revoke_refresh(db, body.refresh_token)
    return {"ok": True}

@router.post("/change-password")
def change_password(
    body: ChangePasswordRequest,
    user: dict = Depends(get_current_user),
    db: Database = Depends(get_db),
):
    if not verify_password(body.old_password, user["password_hash"]):
        raise HTTPException(status_code=401, detail="当前密码错误")
    if len(body.new_password) < 8:
        raise HTTPException(status_code=400, detail="新密码至少 8 位")
    db.execute(
        "UPDATE users SET password_hash = ?, updated_at = datetime('now') WHERE id = ?",
        (hash_password(body.new_password), int(user["id"])),
    )
    # Revoke all refresh tokens after a password change.
    db.execute("UPDATE refresh_tokens SET revoked_at = datetime('now') WHERE user_id = ? AND revoked_at IS NULL", (int(user["id"]),))
    accounts.audit(db, int(user["id"]), "auth.change_password", int(user["id"]), {})
    return {"ok": True}
