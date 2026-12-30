"""Email possession checks for public registration."""

import hashlib
import hmac
import logging
import os
import secrets
import smtplib
import ssl
import time
from email.message import EmailMessage

from fastapi import HTTPException

from . import accounts, security

logger = logging.getLogger(__name__)


def normalized_email(value):
    email = accounts.normalize_email(value)
    if len(email) > 254 or not accounts.validate_email(email):
        raise HTTPException(400, "邮箱格式不正确")
    return email


def _digest(settings, email, code, scope):
    return hmac.new(
        security._secret(settings), f"{scope}:{email}:{code}".encode(), hashlib.sha256
    ).hexdigest()


def deliver(email, code, purpose):
    host = os.environ["SENSORLAB_SMTP_HOST"]
    sender = os.environ["SENSORLAB_SMTP_FROM"]
    message = EmailMessage()
    message["From"] = sender
    message["To"] = email
    message["Subject"] = f"SensorLab {purpose}验证码"
    message.set_content(f"你的{purpose}验证码是 {code}，10 分钟内有效。")
    with smtplib.SMTP_SSL(
        host, int(os.getenv("SENSORLAB_SMTP_PORT", "465")), timeout=8, context=ssl.create_default_context()
    ) as smtp:
        if username := os.getenv("SENSORLAB_SMTP_USER"):
            smtp.login(username, os.environ["SENSORLAB_SMTP_PASSWORD"])
        smtp.send_message(message)


def send_code(db, settings, email, *, reset=False):
    now = int(time.time())
    code = f"{secrets.randbelow(1000000):06d}"
    table = "password_reset_codes" if reset else "registration_codes"
    digest = _digest(settings, email, code, table)
    with db.transaction() as conn:
        conn.execute(f"DELETE FROM {table} WHERE sent_at <= ?", (now - 600,))
        old = conn.execute(f"SELECT sent_at FROM {table} WHERE email = ?", (email,)).fetchone()
        if old and now - old["sent_at"] < 60:
            raise HTTPException(429, "请稍后再试", headers={"Retry-After": str(60 - (now - old["sent_at"]))})
        conn.execute(
            f"INSERT INTO {table} VALUES (?, ?, ?, 0) "
            "ON CONFLICT(email) DO UPDATE SET digest=excluded.digest, sent_at=excluded.sent_at, attempts=0",
            (email, digest, now),
        )
        user = conn.execute("SELECT role, disabled, email_verified FROM users WHERE email = ?", (email,)).fetchone()
    eligible = (user and user["role"] == "user" and not user["disabled"] and user["email_verified"]) if reset else not user
    if not eligible:
        return
    try:
        deliver(email, code, "密码重置" if reset else "注册")
    except (OSError, ValueError, KeyError, smtplib.SMTPException) as error:
        logger.error("Verification email delivery failed (%s)", type(error).__name__)


def _consume_code(conn, settings, email, code, table):
    row = conn.execute(f"SELECT * FROM {table} WHERE email = ?", (email,)).fetchone()
    if not row or int(time.time()) - row["sent_at"] >= 600 or row["attempts"] >= 5:
        return False
    if not hmac.compare_digest(row["digest"], _digest(settings, email, code, table)):
        conn.execute(f"UPDATE {table} SET attempts = attempts + 1 WHERE email = ?", (email,))
        return False
    conn.execute(f"DELETE FROM {table} WHERE email = ?", (email,))
    return True


def register(db, settings, email, password, display_name, code):
    if not 12 <= len(password) <= 256:
        raise HTTPException(400, "密码需为 12 至 256 位")
    user = None
    with db.transaction() as conn:
        if _consume_code(conn, settings, email, code, "registration_codes"):
            user = conn.execute(
                "INSERT INTO users (email, password_hash, display_name, email_verified) VALUES (?, ?, ?, 1) "
                "ON CONFLICT(email) DO NOTHING RETURNING *",
                (email, security.hash_password(password), display_name.strip()),
            ).fetchone()
    if user is None:
        raise HTTPException(400, "验证码无效或已过期，请重新获取")
    return user


def reset_password(db, settings, email, password, code):
    if not 12 <= len(password) <= 256:
        raise HTTPException(400, "密码需为 12 至 256 位")
    changed = None
    with db.transaction() as conn:
        if _consume_code(conn, settings, email, code, "password_reset_codes"):
            changed = conn.execute(
                "UPDATE users SET password_hash=?, updated_at=datetime('now') "
                "WHERE email=? AND role='user' AND disabled=0 AND email_verified=1 RETURNING id",
                (security.hash_password(password), email),
            ).fetchone()
            if changed:
                user_id = changed["id"]
                conn.execute("UPDATE refresh_tokens SET revoked_at=datetime('now') WHERE user_id=?", (user_id,))
                conn.execute(
                    "INSERT INTO password_resets VALUES (?,?) "
                    "ON CONFLICT(user_id) DO UPDATE SET superseded_through=excluded.superseded_through",
                    (user_id, time.time_ns()),
                )
                conn.execute(
                    "INSERT INTO audit_logs (actor_user_id, action, target_user_id) VALUES (?,'auth.reset_password',?)",
                    (user_id, user_id),
                )
    if not changed:
        raise HTTPException(400, "验证码无效或已过期，请重新获取")
