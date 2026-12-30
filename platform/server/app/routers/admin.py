"""Admin API: account/license management (no payment), devices, updates, legacy import."""

from __future__ import annotations

import json
from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Request

from .. import accounts
from ..db import Database, features_json
from ..deps import get_db, require_admin
from ..legacy_rstao import import_rstao_activation_db
from ..module_requests import FEATURES
from ..schemas import (
    CreateUserRequest,
    GrantRequest,
    ImportRstaoRequest,
    ResetPasswordRequest,
    RevokeRequest,
    SetDisabledRequest,
    SetRoleRequest,
    UpdatePublishRequest,
)
from ..security import hash_password

router = APIRouter(prefix="/v1/admin", tags=["admin"])


def _user_or_404(db: Database, user_id: int):
    user = db.query_one("SELECT * FROM users WHERE id = ?", (user_id,))
    if user is None:
        raise HTTPException(status_code=404, detail="用户不存在")
    return user


def _active_admin_count(db: Database) -> int:
    row = db.query_one("SELECT COUNT(*) AS n FROM users WHERE role = 'admin' AND disabled = 0")
    return int(row["n"]) if row else 0


def _user_row_with_entitlement(db: Database, row) -> dict:
    data = accounts.user_public(row)
    data["disabled"] = bool(row["disabled"])
    data["entitlement"] = accounts.entitlement_summary(db, int(row["id"]))
    device_row = db.query_one(
        "SELECT COUNT(*) AS n FROM devices WHERE user_id = ? AND revoked_at IS NULL",
        (int(row["id"]),),
    )
    data["devices_count"] = int(device_row["n"]) if device_row is not None else 0
    return data


@router.get("/stats")
def stats(admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    def one(sql: str, params: tuple = ()) -> int:
        row = db.query_one(sql, params)
        return int(row["n"]) if row is not None else 0

    now = accounts.iso(accounts.utc_now())
    recent = db.query_all(
        "SELECT a.id, a.action, a.created_at, a.payload, u.email AS actor_email, t.email AS target_email "
        "FROM audit_logs a LEFT JOIN users u ON u.id = a.actor_user_id LEFT JOIN users t ON t.id = a.target_user_id "
        "ORDER BY a.id DESC LIMIT 8"
    )
    return {
        "users": one("SELECT COUNT(*) AS n FROM users"),
        "admins": one("SELECT COUNT(*) AS n FROM users WHERE role = 'admin'"),
        "disabled_users": one("SELECT COUNT(*) AS n FROM users WHERE disabled = 1"),
        "licensed_users": one(
            "SELECT COUNT(DISTINCT user_id) AS n FROM entitlements WHERE revoked_at IS NULL "
            "AND (expires_at IS NULL OR expires_at > ?)",
            (now,),
        ),
        "active_devices": one("SELECT COUNT(*) AS n FROM devices WHERE revoked_at IS NULL"),
        "total_devices": one("SELECT COUNT(*) AS n FROM devices"),
        "legacy_codes": one("SELECT COUNT(*) AS n FROM legacy_codes"),
        "legacy_licenses": one("SELECT COUNT(*) AS n FROM legacy_licenses"),
        "updates": one("SELECT COUNT(*) AS n FROM updates"),
        "recent_audit": [dict(row) for row in recent],
    }


@router.get("/users")
def list_users(
    query: str = "",
    limit: int = 50,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    limit = max(1, min(limit, 200))
    if query.strip():
        like = "%" + query.strip().lower() + "%"
        rows = db.query_all(
            "SELECT * FROM users WHERE lower(email) LIKE ? OR lower(display_name) LIKE ? ORDER BY id DESC LIMIT ?",
            (like, like, limit),
        )
    else:
        rows = db.query_all("SELECT * FROM users ORDER BY id DESC LIMIT ?", (limit,))
    return {"users": [_user_row_with_entitlement(db, row) for row in rows]}


@router.post("/users")
def create_user(body: CreateUserRequest, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    role = body.role if body.role in ("user", "admin") else "user"
    try:
        user = accounts.create_user(db, body.email, body.password, body.display_name, role=role)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    accounts.audit(db, int(admin["id"]), "admin.create_user", int(user["id"]), {"email": user["email"], "role": role})
    return {"ok": True, "user": _user_row_with_entitlement(db, user)}


@router.get("/users/{user_id}")
def get_user(user_id: int, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    user = _user_or_404(db, user_id)
    entitlements = db.query_all("SELECT * FROM entitlements WHERE user_id = ? ORDER BY id DESC", (user_id,))
    devices = db.query_all("SELECT * FROM devices WHERE user_id = ? ORDER BY id DESC", (user_id,))
    data = accounts.user_public(user)
    data["disabled"] = bool(user["disabled"])
    return {
        "user": data,
        "entitlements": [dict(row) for row in entitlements],
        "devices": [accounts.device_public(row) for row in devices],
    }


@router.post("/users/{user_id}/grant")
def grant(
    user_id: int,
    body: GrantRequest,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    _user_or_404(db, user_id)
    if body.replace and set(body.features) - FEATURES:
        raise HTTPException(400, "包含未知的模块权限")
    expires_at = None
    if body.expires_at:
        parsed = accounts.parse_iso(body.expires_at)
        if parsed is None:
            raise HTTPException(status_code=400, detail="expires_at 需要 ISO 时间，例如 2026-12-31T23:59:59Z")
        expires_at = accounts.iso(parsed)
    with db.transaction() as conn:
        previous = conn.execute(
            "SELECT plan, features, expires_at FROM entitlements WHERE user_id=? AND revoked_at IS NULL "
            "AND (expires_at IS NULL OR expires_at>datetime('now'))", (user_id,),
        ).fetchall()
        if body.replace:
            conn.execute(
                "UPDATE entitlements SET revoked_at=datetime('now') WHERE user_id=? AND revoked_at IS NULL",
                (user_id,),
            )
        ent_id = None
        if not body.replace or body.features:
            ent_id = conn.execute(
                "INSERT INTO entitlements(user_id,plan,features,source,note,expires_at) VALUES (?,?,?,'admin',?,?)",
                (user_id, body.plan.strip() or "standard", features_json(body.features), body.note, expires_at),
            ).lastrowid
        conn.execute(
            "INSERT INTO audit_logs(actor_user_id,action,target_user_id,payload) VALUES (?,'admin.grant',?,?)",
            (admin["id"], user_id, json.dumps({
                "plan": body.plan, "features": body.features, "expires_at": expires_at,
                "previous": [dict(row) for row in previous], "replace": body.replace,
            }, ensure_ascii=False)),
        )
    return {"ok": True, "entitlement_id": ent_id, "entitlement": accounts.entitlement_summary(db, user_id)}


@router.post("/users/{user_id}/revoke")
def revoke(
    user_id: int,
    body: RevokeRequest,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    _user_or_404(db, user_id)
    db.execute(
        "UPDATE entitlements SET revoked_at = datetime('now') WHERE user_id = ? AND revoked_at IS NULL",
        (user_id,),
    )
    accounts.audit(db, int(admin["id"]), "admin.revoke", user_id, {"reason": body.reason})
    return {"ok": True, "entitlement": accounts.entitlement_summary(db, user_id)}


@router.post("/users/{user_id}/disable")
def set_disabled(
    user_id: int,
    body: SetDisabledRequest,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    user = _user_or_404(db, user_id)
    if int(user["id"]) == int(admin["id"]) and body.disabled:
        raise HTTPException(status_code=400, detail="不能禁用自己的账号")
    if body.disabled and user["role"] == "admin" and _active_admin_count(db) <= 1:
        raise HTTPException(status_code=400, detail="至少需要保留一个可用的管理员")
    db.execute(
        "UPDATE users SET disabled = ?, updated_at = datetime('now') WHERE id = ?",
        (1 if body.disabled else 0, user_id),
    )
    if body.disabled:
        db.execute("UPDATE refresh_tokens SET revoked_at = datetime('now') WHERE user_id = ? AND revoked_at IS NULL", (user_id,))
    accounts.audit(db, int(admin["id"]), "admin.disable" if body.disabled else "admin.enable", user_id, {"reason": body.reason})
    return {"ok": True, "disabled": bool(body.disabled)}


@router.post("/users/{user_id}/role")
def set_role(
    user_id: int,
    body: SetRoleRequest,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    if body.role not in ("user", "admin"):
        raise HTTPException(status_code=400, detail="role 只能是 user 或 admin")
    user = _user_or_404(db, user_id)
    if int(user["id"]) == int(admin["id"]) and body.role != "admin":
        raise HTTPException(status_code=400, detail="不能撤销自己的管理员角色")
    if user["role"] == "admin" and body.role != "admin" and _active_admin_count(db) <= 1:
        raise HTTPException(status_code=400, detail="至少需要保留一个管理员")
    db.execute("UPDATE users SET role = ?, updated_at = datetime('now') WHERE id = ?", (body.role, user_id))
    accounts.audit(db, int(admin["id"]), "admin.set_role", user_id, {"role": body.role})
    return {"ok": True, "role": body.role}


@router.post("/users/{user_id}/reset-password")
def reset_password(
    user_id: int,
    body: ResetPasswordRequest,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    if len(body.new_password) < 8:
        raise HTTPException(status_code=400, detail="新密码至少 8 位")
    _user_or_404(db, user_id)
    db.execute(
        "UPDATE users SET password_hash = ?, updated_at = datetime('now') WHERE id = ?",
        (hash_password(body.new_password), user_id),
    )
    db.execute("UPDATE refresh_tokens SET revoked_at = datetime('now') WHERE user_id = ? AND revoked_at IS NULL", (user_id,))
    accounts.audit(db, int(admin["id"]), "admin.reset_password", user_id, {})
    return {"ok": True}


def _delete_user_impl(db: Database, admin: dict, user_id: int) -> dict:
    user = _user_or_404(db, user_id)
    if int(user["id"]) == int(admin["id"]):
        raise HTTPException(status_code=400, detail="不能删除自己的账号")
    if user["role"] == "admin" and _active_admin_count(db) <= 1:
        raise HTTPException(status_code=400, detail="至少需要保留一个管理员")
    db.execute("DELETE FROM users WHERE id = ?", (user_id,))
    accounts.audit(db, int(admin["id"]), "admin.delete_user", None, {"email": user["email"]})
    return {"ok": True}


# DELETE is kept for API clients; POST alias is used by the web console because some
# networks/gateways reset the DELETE method on plain HTTP.
@router.delete("/users/{user_id}")
def delete_user(user_id: int, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    return _delete_user_impl(db, admin, user_id)


@router.post("/users/{user_id}/delete")
def delete_user_post(user_id: int, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    return _delete_user_impl(db, admin, user_id)


@router.get("/devices")
def list_devices(
    query: str = "",
    limit: int = 100,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    limit = max(1, min(limit, 500))
    sql = (
        "SELECT d.*, u.email AS user_email, u.display_name AS user_name FROM devices d "
        "JOIN users u ON u.id = d.user_id"
    )
    params: list = []
    if query.strip():
        like = "%" + query.strip().lower() + "%"
        sql += " WHERE lower(u.email) LIKE ? OR lower(d.name) LIKE ?"
        params.extend([like, like])
    sql += " ORDER BY d.last_seen_at DESC LIMIT ?"
    params.append(limit)
    rows = db.query_all(sql, tuple(params))
    result = []
    for row in rows:
        data = dict(row)
        data["revoked"] = data.get("revoked_at") is not None
        result.append(data)
    return {"devices": result}


def _revoke_device_impl(db: Database, admin: dict, device_id: int) -> dict:
    row = db.query_one("SELECT * FROM devices WHERE id = ?", (device_id,))
    if row is None:
        raise HTTPException(status_code=404, detail="设备不存在")
    db.execute("UPDATE devices SET revoked_at = datetime('now') WHERE id = ?", (device_id,))
    accounts.audit(db, int(admin["id"]), "admin.revoke_device", int(row["user_id"]), {"device_id": device_id})
    return {"ok": True}


@router.delete("/devices/{device_id}")
def revoke_device(device_id: int, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    return _revoke_device_impl(db, admin, device_id)


@router.post("/devices/{device_id}/unbind")
def revoke_device_post(device_id: int, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    return _revoke_device_impl(db, admin, device_id)


@router.get("/updates")
def list_updates(limit: int = 50, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    limit = max(1, min(limit, 200))
    rows = db.query_all("SELECT * FROM updates ORDER BY published_at DESC LIMIT ?", (limit,))
    return {"updates": [dict(row) for row in rows]}


@router.post("/updates")
def publish_update(
    body: UpdatePublishRequest,
    request: Request,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    published_at = accounts.iso(accounts.utc_now())
    manifest = {
        "platform": body.platform,
        "channel": body.channel,
        "version": body.version,
        "url": body.url,
        "sha256": body.sha256.lower(),
        "notes": body.notes,
        "published_at": published_at,
    }
    signature = request.app.state.keys.sign_blob(manifest)
    db.execute(
        "INSERT INTO updates (platform, channel, version, url, sha256, notes, signature, published_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
        "ON CONFLICT(platform, channel, version) DO UPDATE SET url = excluded.url, sha256 = excluded.sha256, "
        "notes = excluded.notes, signature = excluded.signature, published_at = excluded.published_at",
        (body.platform, body.channel, body.version, body.url, body.sha256.lower(), body.notes, signature, published_at),
    )
    accounts.audit(db, int(admin["id"]), "admin.publish_update", None, manifest)
    return {"ok": True, "signature": signature, "manifest": manifest}


@router.post("/import-rstao")
def import_rstao(
    body: ImportRstaoRequest,
    request: Request,
    admin: dict = Depends(require_admin),
    db: Database = Depends(get_db),
):
    path = Path(body.path)
    if not path.exists():
        raise HTTPException(status_code=400, detail="文件不存在：" + str(path))
    stats = import_rstao_activation_db(path, db, request.app.state.settings.rstao_public_key_pem or None)
    accounts.audit(db, int(admin["id"]), "admin.import_rstao", None, {"path": str(path), **stats})
    return {"ok": True, "stats": stats}


@router.get("/audit")
def audit_logs(limit: int = 100, admin: dict = Depends(require_admin), db: Database = Depends(get_db)):
    limit = max(1, min(limit, 500))
    rows = db.query_all(
        "SELECT a.*, u.email AS actor_email, t.email AS target_email FROM audit_logs a "
        "LEFT JOIN users u ON u.id = a.actor_user_id LEFT JOIN users t ON t.id = a.target_user_id "
        "ORDER BY a.id DESC LIMIT ?",
        (limit,),
    )
    return {"logs": [dict(row) for row in rows]}
