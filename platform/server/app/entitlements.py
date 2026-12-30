"""Entitlement / update signing keys (RSA-PSS).

The server keeps the private key in its data directory (never in git). Clients
receive the public key at build time and verify signed entitlement blobs and
update manifests offline.
"""

from __future__ import annotations

import base64
import json
from pathlib import Path
from typing import Any

from Crypto.Hash import SHA256
from Crypto.PublicKey import RSA
from Crypto.Signature import pss


def _b64e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def _b64d(text: str) -> bytes:
    padding = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode((text + padding).encode("ascii"))


def canonical_bytes(payload: dict[str, Any]) -> bytes:
    return json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


class SigningKeys:
    def __init__(self, key_dir: Path):
        self.key_dir = Path(key_dir)
        self.key_dir.mkdir(parents=True, exist_ok=True)
        self.private_path = self.key_dir / "entitlement_private.pem"
        self.public_path = self.key_dir / "entitlement_public.pem"
        self._private = None

    def ensure(self) -> None:
        if self.private_path.exists() and self.public_path.exists():
            return
        key = RSA.generate(3072)
        self.private_path.write_bytes(key.export_key(format="PEM"))
        self.public_path.write_bytes(key.publickey().export_key(format="PEM"))
        try:
            self.private_path.chmod(0o600)
        except Exception:
            pass

    @property
    def private_key(self):
        if self._private is None:
            self.ensure()
            self._private = RSA.import_key(self.private_path.read_bytes())
        return self._private

    def public_pem(self) -> str:
        self.ensure()
        return self.public_path.read_text(encoding="ascii")

    def sign_blob(self, payload: dict[str, Any]) -> str:
        signature = pss.new(self.private_key, salt_bytes=32).sign(SHA256.new(canonical_bytes(payload)))
        body = _b64e(canonical_bytes(payload))
        return "sigv1." + body + "." + _b64e(signature)

    @staticmethod
    def verify_blob(token: str, public_pem: str) -> dict[str, Any]:
        prefix, body, sig_b64 = token.split(".")
        if prefix != "sigv1":
            raise ValueError("unsupported signature version")
        payload_bytes = _b64d(body)
        pss.new(RSA.import_key(public_pem)).verify(SHA256.new(payload_bytes), _b64d(sig_b64))
        data = json.loads(payload_bytes)
        if not isinstance(data, dict):
            raise ValueError("payload is not an object")
        return data
