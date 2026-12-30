"""Account, device, token and entitlement helpers shared by routers."""

from __future__ import annotations

import json
import re
import sqlite3
from datetime import datetime, timedelta, timezone
from typing import Any

from . import security
from .db import Database, features_json
from .schemas import DeviceInfo

EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def iso(dt: datetime) -> str:
    return dt.strftime("%Y-%m-%d %H:%M:%S")


def parse_iso(value: str | None) -> datetime | None:
    if not value:
        return None
    text = value.strip().replace("Z", "+00:00")
    try:
        dt = datetime.fromisoformat(text)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        return dt.astimezone(timezone.utc)
    except ValueError:
        return None


def normalize_email(email: str) -> str:
    return email.strip().lower()


def validate_email(email: str) -> bool:
    return bool(EMAIL_RE.match(email))


def user_public(row: sqlite3.Row | dict[str, Any]) -> dict[str, Any]:
    data = dict(row)
    return {
        "id": data["id"],
        "email": data["email"],
        "display_name": data.get("display_name", ""),
        "role": data.get("role", "user"),
        "email_verified": bool(data.get("email_verified", 0)),
        "created_at": data.get("created_at"),
    }


def find_user_by_email(db: Database, email: str) -> sqlite3.Row | None:
    return db.query_one("SELECT * FROM users WHERE email = ?", (normalize_email(email),))


def create_user(
    db: Database,
    email: str,
    password: str,
    display_name: str = "",
    role: str = "user",
    verified: bool = True,
) -> sqlite3.Row:
    if not validate_email(email):
        raise ValueError("邮箱格式不正确")
    if len(password) < 8:
        raise ValueError("密码至少 8 位")
    password_hash = security.hash_password(password)
    try:
        user_id = db.execute(
            "INSERT INTO users (email, password_hash, display_name, role, email_verified) VALUES (?, ?, ?, ?, ?)",
            (normalize_email(email), password_hash, display_name.strip(), role, 1 if verified else 0),
        )
    except sqlite3.IntegrityError as exc:
        raise ValueError("该邮箱已注册") from exc
    return db.query_one("SELECT * FROM users WHERE id = ?", (user_id,))  # type: ignore[return-value]


def upsert_device(db: Database, user_id: int, device: DeviceInfo) -> int:
    platform = (device.platform or "pc").strip().lower()[:16]
    fingerprint = (device.fingerprint_hash or "").strip()[:128]
    name = (device.name or "").strip()[:80]
    if not fingerprint:
        raise ValueError("设备指纹不能为空")
    row = db.query_one(
        "SELECT * FROM devices WHERE user_id = ? AND platform = ? AND fingerprint_hash = ?",
        (user_id, platform, fingerprint),
    )
    if row is not None:
        db.execute(
            "UPDATE devices SET name = ?, revoked_at = NULL, last_seen_at = datetime('now') WHERE id = ?",
            (name or row["name"], row["id"]),
        )
        return int(row["id"])
    device_id = db.execute(
        "INSERT INTO devices (user_id, name, platform, fingerprint_hash) VALUES (?, ?, ?, ?)",
        (user_id, name, platform, fingerprint),
    )
    return device_id


def device_public(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": row["id"],
        "name": row["name"],
        "platform": row["platform"],
        "fingerprint_hash": row["fingerprint_hash"],
        "last_seen_at": row["last_seen_at"],
        "created_at": row["created_at"],
        "revoked": row["revoked_at"] is not None,
    }


def _issue_tokens(conn, settings: Any, user: sqlite3.Row, device_id: int | None) -> dict[str, Any]:
    access = security.create_access_token(settings, int(user["id"]), str(user["role"]))
    refresh = security.new_refresh_token()
    expires = iso(utc_now() + timedelta(days=int(settings.refresh_ttl_days)))
    conn.execute(
        "INSERT INTO refresh_tokens (user_id, device_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
        (int(user["id"]), device_id, security.hash_refresh_token(refresh), expires),
    )
    return {"access_token": access, "refresh_token": refresh, "token_type": "Bearer", "expires_in": int(settings.token_ttl_seconds)}


def issue_tokens(db: Database, settings: Any, user: sqlite3.Row, device_id: int | None) -> dict[str, Any] | None:
    with db.transaction() as conn:
        current = conn.execute("SELECT * FROM users WHERE id=?", (user["id"],)).fetchone()
        if current is None or current["disabled"] or current["password_hash"] != user["password_hash"]:
            return None
        return _issue_tokens(conn, settings, current, device_id)


def rotate_refresh(db: Database, settings: Any, refresh_token: str) -> dict[str, Any] | None:
    token_hash = security.hash_refresh_token(refresh_token)
    with db.transaction() as conn:
        row = conn.execute("SELECT * FROM refresh_tokens WHERE token_hash = ?", (token_hash,)).fetchone()
        if row is None or row["revoked_at"] is not None or row["expires_at"] <= iso(utc_now()):
            return None
        user = conn.execute("SELECT * FROM users WHERE id = ?", (row["user_id"],)).fetchone()
        if user is None or user["disabled"]:
            return None
        conn.execute("UPDATE refresh_tokens SET revoked_at = datetime('now') WHERE id = ?", (row["id"],))
        tokens = _issue_tokens(conn, settings, user, row["device_id"])
    return {"tokens": tokens, "user": user_public(user), "device_id": row["device_id"]}


def revoke_refresh(db: Database, refresh_token: str) -> None:
    token_hash = security.hash_refresh_token(refresh_token)
    db.execute("UPDATE refresh_tokens SET revoked_at = datetime('now') WHERE token_hash = ? AND revoked_at IS NULL", (token_hash,))


def active_entitlements(db: Database, user_id: int) -> list[sqlite3.Row]:
    rows = db.query_all(
        "SELECT * FROM entitlements WHERE user_id = ? AND revoked_at IS NULL "
        "AND (expires_at IS NULL OR expires_at > datetime('now')) ORDER BY created_at ASC",
        (user_id,),
    )
    return rows


def entitlement_summary(db: Database, user_id: int) -> dict[str, Any]:
    rows = active_entitlements(db, user_id)
    if not rows:
        return {"licensed": False, "plan": None, "features": [], "expires_at": None}
    features: set[str] = set()
    expires: list[str] = []
    plan = "standard"
    for row in rows:
        try:
            features.update(json.loads(row["features"] or "[]"))
        except Exception:
            pass
        if row["expires_at"]:
            expires.append(row["expires_at"])
        if row["plan"] == "pro":
            plan = "pro"
    return {
        "licensed": True,
        "plan": plan,
        "features": sorted(features),
        "expires_at": max(expires) if expires and len(expires) == len(rows) else None,
    }


def grant_entitlement(
    db: Database,
    user_id: int,
    plan: str,
    features: list[str],
    expires_at: str | None,
    source: str,
    note: str = "",
    legacy_ref: str | None = None,
) -> int:
    return db.execute(
        "INSERT INTO entitlements (user_id, plan, features, source, note, legacy_ref, expires_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?)",
        (user_id, plan, features_json(features), source, note, legacy_ref, expires_at),
    )


def audit(db: Database, actor_user_id: int | None, action: str, target_user_id: int | None = None, payload: dict[str, Any] | None = None, ip: str = "") -> None:
    db.execute(
        "INSERT INTO audit_logs (actor_user_id, action, target_user_id, payload, ip) VALUES (?, ?, ?, ?, ?)",
        (actor_user_id, action, target_user_id, json.dumps(payload or {}, ensure_ascii=False), ip),
    )
