"""Password hashing and signed session tokens."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import secrets
import time
from tempfile import NamedTemporaryFile
from pathlib import Path
from typing import Any

from argon2 import PasswordHasher
from argon2.exceptions import InvalidHashError, VerificationError

_PASSWORD_HASHER = PasswordHasher()

_SCRYPT_DKLEN = 32


def _b64e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def _b64d(text: str) -> bytes:
    padding = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode((text + padding).encode("ascii"))


def hash_password(password: str) -> str:
    if len(password) < 8:
        raise ValueError("password must be at least 8 characters")
    return _PASSWORD_HASHER.hash(password)


def verify_password(password: str, stored: str) -> bool:
    if stored.startswith("$argon2id$"):
        try:
            return _PASSWORD_HASHER.verify(stored, password)
        except (InvalidHashError, VerificationError):
            return False
    try:
        scheme, n, r, p, salt_b64, hash_b64 = stored.split("$")
        if scheme != "scrypt":
            return False
        digest = hashlib.scrypt(
            password.encode("utf-8"),
            salt=_b64d(salt_b64),
            n=int(n),
            r=int(r),
            p=int(p),
            dklen=_SCRYPT_DKLEN,
        )
        return hmac.compare_digest(digest, _b64d(hash_b64))
    except Exception:
        return False


def _load_secret(path: Path) -> bytes:
    try:
        return path.read_bytes()
    except FileNotFoundError:
        path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as temp:
        temp.write(os.urandom(48))
    try:
        try:
            os.link(temp.name, path)
        except FileExistsError:
            pass
        return path.read_bytes()
    finally:
        os.unlink(temp.name)


def _secret(settings: Any) -> bytes:
    return _load_secret(Path(settings.secret_path))


def canonical_json(payload: dict[str, Any]) -> bytes:
    return json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def create_access_token(settings: Any, user_id: int, role: str, ttl_seconds: int | None = None) -> str:
    ttl = int(ttl_seconds if ttl_seconds is not None else settings.token_ttl_seconds)
    now = int(time.time())
    payload = {"v": 1, "typ": "access", "sub": int(user_id), "role": role, "iat": now, "issued_ns": time.time_ns(), "exp": now + ttl}
    body = _b64e(canonical_json(payload))
    sig = hmac.new(_secret(settings), body.encode("ascii"), hashlib.sha256).digest()
    return "v1.{}".format(body) + "." + _b64e(sig)


def verify_access_token(settings: Any, token: str) -> dict[str, Any] | None:
    try:
        prefix, body, sig_b64 = token.split(".")
        if prefix != "v1":
            return None
        expected = hmac.new(_secret(settings), body.encode("ascii"), hashlib.sha256).digest()
        if not hmac.compare_digest(expected, _b64d(sig_b64)):
            return None
        payload = json.loads(_b64d(body))
        if payload.get("typ") != "access" or payload.get("exp", 0) < int(time.time()):
            return None
        return payload
    except Exception:
        return None


def new_refresh_token() -> str:
    return secrets.token_urlsafe(40)


def hash_refresh_token(token: str) -> str:
    return "sha256$" + hashlib.sha256(token.encode("utf-8")).hexdigest()
