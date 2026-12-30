"""Verify signed entitlement tokens (sigv1) on the PC."""

from __future__ import annotations

import base64
import json
import time
from pathlib import Path
from typing import Any

from Crypto.Hash import SHA256
from Crypto.PublicKey import RSA
from Crypto.Signature import pss


class EntitlementError(ValueError):
    pass


def _b64d(text: str) -> bytes:
    padding = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode((text + padding).encode("ascii"))


def verify_entitlement(token: str, public_pem: str, platform: str = "pc", skew_seconds: int = 300) -> dict[str, Any]:
    try:
        prefix, body, sig_b64 = token.strip().split(".")
    except ValueError as exc:
        raise EntitlementError("授权令牌格式错误") from exc
    if prefix != "sigv1":
        raise EntitlementError("不支持的签名版本")
    payload_bytes = _b64d(body)
    try:
        pss.new(RSA.import_key(public_pem)).verify(SHA256.new(payload_bytes), _b64d(sig_b64))
    except Exception as exc:
        raise EntitlementError("授权签名校验失败") from exc
    payload = json.loads(payload_bytes.decode("utf-8"))
    if payload.get("v") != 1:
        raise EntitlementError("授权版本不支持")
    exp = int(payload.get("exp", 0))
    if exp < int(time.time()) - skew_seconds:
        raise EntitlementError("授权已过期")
    if payload.get("platform") not in (None, platform):
        raise EntitlementError("授权平台不匹配")
    return payload


def load_public_key(path: str | Path) -> str:
    text = Path(path).read_text(encoding="ascii")
    RSA.import_key(text)
    return text
