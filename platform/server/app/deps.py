"""FastAPI dependencies: DB/settings/keys from app state and auth guards."""

from __future__ import annotations

from fastapi import Depends, HTTPException, Request

from . import security
from .db import Database


def get_db(request: Request) -> Database:
    return request.app.state.db


def get_settings(request: Request):
    return request.app.state.settings


def get_keys(request: Request):
    return request.app.state.keys


def _bearer(request: Request) -> str:
    header = request.headers.get("Authorization", "")
    if not header.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="缺少登录凭据")
    return header.split(" ", 1)[1].strip()


def get_current_user(request: Request, db: Database = Depends(get_db)) -> dict:
    payload = security.verify_access_token(request.app.state.settings, _bearer(request))
    if payload is None:
        raise HTTPException(status_code=401, detail="登录已过期，请重新登录")
    row = db.query_one("SELECT * FROM users WHERE id = ?", (int(payload["sub"]),))
    if row is None or int(row["disabled"]) == 1:
        raise HTTPException(status_code=403, detail="账号不可用")
    reset = db.query_one("SELECT superseded_through FROM password_resets WHERE user_id=?", (row["id"],))
    if reset and payload.get("issued_ns", 0) <= reset["superseded_through"]:
        raise HTTPException(401, "登录已过期，请重新登录")
    return dict(row)


def require_admin(request: Request, db: Database = Depends(get_db)) -> dict:
    import hashlib
    import time

    digest = hashlib.sha256(_bearer(request).encode()).hexdigest()
    row = db.query_one(
        "SELECT u.* FROM admin_sessions s JOIN users u ON u.id=s.user_id "
        "WHERE s.digest=? AND s.expires_at>? AND u.disabled=0 AND u.role='admin'",
        (digest, int(time.time())),
    )
    if row is None:
        raise HTTPException(status_code=401, detail="请单独登录管理员账号")
    return dict(row)
