"""RSTao-Tool legacy license compatibility.

RSTao-Tool 3.x ships RSA v2 license keys in the form:

    RSTAO-LIC-v2.<base64url(canonical_json_payload)>.<base64url(pkcs1v15_sha256_signature)>

Payload fields: version, issued_at, machine_code, expire_ts, type, features.

This module verifies those keys with a deployment-specific public key, and imports the old activation server SQLite database so
existing activation codes can be redeemed into a SensorLab account.
"""

from __future__ import annotations

import base64
import json
import sqlite3
from pathlib import Path
from typing import Any

from Crypto.Hash import SHA256
from Crypto.PublicKey import RSA
from Crypto.Signature import pkcs1_15

LICENSE_KEY_PREFIX = "RSTAO-LIC-v2."




def _b64d(text: str) -> bytes:
    padding = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode((text + padding).encode("ascii"))


def _canonical(payload: dict[str, Any]) -> bytes:
    return json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


class LegacyLicenseError(ValueError):
    pass


def verify_rstao_license(license_key: str, public_pem: str | None = None) -> dict[str, Any]:
    key = (public_pem or "").strip()
    if not key:
        raise LegacyLicenseError("未配置旧版授权公钥")
    if not license_key.startswith(LICENSE_KEY_PREFIX):
        raise LegacyLicenseError("不是 RSTAO-LIC-v2 授权")
    parts = license_key[len(LICENSE_KEY_PREFIX):].split(".")
    if len(parts) != 2:
        raise LegacyLicenseError("授权格式错误")
    body = _b64d(parts[0])
    signature = _b64d(parts[1])
    try:
        pkcs1_15.new(RSA.import_key(key)).verify(SHA256.new(body), signature)
    except Exception as exc:
        raise LegacyLicenseError("授权签名校验失败") from exc
    try:
        payload = json.loads(body.decode("utf-8"))
    except Exception as exc:
        raise LegacyLicenseError("授权内容不是合法 JSON") from exc
    if payload.get("version") != 2:
        raise LegacyLicenseError("不支持的授权版本")
    if "machine_code" not in payload or "expire_ts" not in payload:
        raise LegacyLicenseError("授权字段不完整")
    return payload


def _open_ro(path: Path) -> sqlite3.Connection:
    # Open with the plain path (URI escaping of non-ASCII Windows paths is fragile);
    # the importer only issues SELECT statements against this handle.
    conn = sqlite3.connect(str(Path(path).resolve()))
    conn.row_factory = sqlite3.Row
    return conn


def import_rstao_activation_db(source_db: Path, db: Any, public_pem: str | None = None) -> dict[str, int]:
    """Idempotently import RSTao activation codes/records into SensorLab tables."""
    source = _open_ro(Path(source_db))
    stats = {"codes": 0, "codes_skipped": 0, "records": 0, "licenses": 0, "invalid_licenses": 0}
    try:
        target = db.connect()
        try:
            target.execute("BEGIN IMMEDIATE")
            for row in source.execute("SELECT * FROM activation_codes"):
                try:
                    target.execute(
                        "INSERT OR IGNORE INTO legacy_codes "
                        "(code, license_type, max_activations, current_activations, expire_days, expire_date, is_active, notes) "
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        (
                            str(row["code"]).strip().upper(),
                            row["license_type"],
                            int(row["max_activations"]),
                            int(row["current_activations"]),
                            row["expire_days"],
                            row["expire_date"],
                            int(row["is_active"]),
                            row["notes"] or "",
                        ),
                    )
                    stats["codes"] += target.total_changes > 0
                except Exception:
                    stats["codes_skipped"] += 1
            for row in source.execute("SELECT * FROM activation_records"):
                license_key = (row["license_key"] or "").strip()
                if license_key:
                    try:
                        payload = verify_rstao_license(license_key, public_pem)
                        target.execute(
                            "INSERT OR IGNORE INTO legacy_licenses (license_key, machine_code, payload) VALUES (?, ?, ?)",
                            (license_key, str(payload.get("machine_code", "")), json.dumps(payload, ensure_ascii=False)),
                        )
                        stats["licenses"] += 1
                    except Exception:
                        stats["invalid_licenses"] += 1
                target.execute(
                    "INSERT OR IGNORE INTO legacy_records "
                    "(activation_code, device_fingerprint, machine_code_hash, license_key, activated_at, ip_address) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    (
                        str(row["activation_code"] or ""),
                        str(row["device_fingerprint"] or ""),
                        str(row["machine_code_hash"] or ""),
                        license_key,
                        str(row["activated_at"] or ""),
                        str(row["ip_address"] or ""),
                    ),
                )
                stats["records"] += 1
            target.execute("COMMIT")
        except Exception:
            target.execute("ROLLBACK")
            raise
        finally:
            target.close()
    finally:
        source.close()
    return stats
