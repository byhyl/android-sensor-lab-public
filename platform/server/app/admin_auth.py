"""Short-lived administrator sessions, independent of client access tokens."""

import hashlib
import secrets
import time

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field

from . import accounts, rate_limit, security
from .deps import get_db, require_admin

router = APIRouter(prefix="/v1/admin/auth", tags=["admin"])


class AdminLogin(BaseModel):
    email: str = Field(max_length=254)
    password: str = Field(max_length=256)


@router.post("/login")
def login(body: AdminLogin, request: Request, db=Depends(get_db)):
    email = accounts.normalize_email(body.email)
    rate_limit.enforce(db, request, "admin-login-ip", 15, 300)
    rate_limit.enforce(db, request, "admin-login-email", 8, 300, identity=email)
    user = accounts.find_user_by_email(db, email)
    failure = HTTPException(401, "管理员账号或密码不正确")
    if not user or user["disabled"] or user["role"] != "admin":
        raise failure
    if not security.verify_password(body.password, user["password_hash"]):
        raise failure
    now = int(time.time())
    token = secrets.token_urlsafe(32)
    with db.transaction() as conn:
        current = conn.execute("SELECT role, disabled, password_hash FROM users WHERE id=?", (user["id"],)).fetchone()
        if not current or current["role"] != "admin" or current["disabled"] or current["password_hash"] != user["password_hash"]:
            raise failure
        conn.execute("DELETE FROM admin_sessions WHERE expires_at<=?", (now,))
        conn.execute("INSERT INTO admin_sessions VALUES (?,?,?)", (digest(token), user["id"], now + 900))
    accounts.audit(db, user["id"], "admin.login", user["id"])
    return {"access_token": token, "user": accounts.user_public(user)}


def digest(token):
    return hashlib.sha256(token.encode()).hexdigest()


@router.get("/me")
def me(admin=Depends(require_admin)):
    return {"user": accounts.user_public(admin)}


@router.post("/logout")
def logout(request: Request, db=Depends(get_db), admin=Depends(require_admin)):
    db.execute("DELETE FROM admin_sessions WHERE digest=?", (digest(request.headers["Authorization"].split(" ", 1)[1].strip()),))
    return {"ok": True}
