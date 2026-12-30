"""RSTao legacy redemption: activation codes and signed license keys."""

from __future__ import annotations

import json
import time
from datetime import datetime, timezone

from fastapi import APIRouter, Depends, HTTPException, Request

from .. import accounts, rate_limit
from ..db import Database
from ..deps import get_db
from ..legacy_rstao import LegacyLicenseError, verify_rstao_license
from ..schemas import LegacyRedeemRequest
from ..security import verify_password

router = APIRouter(prefix="/v1/legacy", tags=["legacy"])

DEFAULT_FEATURES = ["core", "calibration", "quality", "reports"]


def _now_ts() -> float:
    return time.time()


def _plan_from_type(license_type: str, features: list[str] | None = None) -> tuple[str, list[str]]:
    text = (license_type or "standard").strip().lower()
    merged = list(DEFAULT_FEATURES)
    if features:
        for item in features:
            if isinstance(item, str) and item.strip() and item.strip() not in merged:
                merged.append(item.strip())
    if "pro" in text or "professional" in text or "专业" in text:
        for feature in ("gnss_ppk", "ins_fusion"):
            if feature not in merged:
                merged.append(feature)
        return "pro", merged
    if "offline" in text or "离线" in text:
        return "offline", ["core"]
    return "standard", merged


def _existing_account(body: LegacyRedeemRequest, db: Database) -> dict:
    user = accounts.find_user_by_email(db, body.email)
    if user is None or user["disabled"] or not verify_password(body.password, user["password_hash"]):
        raise HTTPException(401, "请先注册并验证邮箱，再使用正确的账号和密码迁移旧授权")
    return dict(user)


@router.post("/redeem")
def redeem(body: LegacyRedeemRequest, request: Request, db: Database = Depends(get_db)):
    rate_limit.enforce(db, request, "legacy-redeem", 20, 60)
    user = _existing_account(body, db)
    summary: dict
    if body.kind == "activation_code":
        code = body.secret.strip().upper()
        row = db.query_one("SELECT * FROM legacy_codes WHERE code = ?", (code,))
        if row is None:
            raise HTTPException(status_code=404, detail="旧激活码不存在（请确认已从 RSTao 服务器导入）")
        if int(row["is_active"]) != 1:
            raise HTTPException(status_code=400, detail="旧激活码已停用")
        if row["redeemed_by_user_id"] is not None and int(row["redeemed_by_user_id"]) != int(user["id"]):
            raise HTTPException(status_code=409, detail="旧激活码已被其他账号使用")
        if int(row["current_activations"]) >= int(row["max_activations"]):
            raise HTTPException(status_code=409, detail="旧激活码激活次数已用完")
        if row["expire_date"]:
            parsed = accounts.parse_iso(str(row["expire_date"]))
            if parsed is not None and parsed < datetime.now(timezone.utc):
                raise HTTPException(status_code=400, detail="旧激活码已过期")
        plan, features = _plan_from_type(str(row["license_type"]))
        expires_at = None
        if row["expire_date"]:
            parsed = accounts.parse_iso(str(row["expire_date"]))
            expires_at = accounts.iso(parsed) if parsed else None
        elif row["expire_days"]:
            expires_at = accounts.iso(accounts.utc_now() + __import__("datetime").timedelta(days=int(row["expire_days"])))
        ent_id = accounts.grant_entitlement(
            db,
            int(user["id"]),
            plan,
            features,
            expires_at,
            source="legacy_activation_code",
            note="RSTao 旧激活码迁移",
            legacy_ref=code,
        )
        db.execute(
            "UPDATE legacy_codes SET redeemed_by_user_id = ?, redeemed_at = datetime('now'), current_activations = current_activations + 1 WHERE code = ?",
            (int(user["id"]), code),
        )
        legacy_ref = code
    elif body.kind == "license_key":
        key = body.secret.strip()
        try:
            payload = verify_rstao_license(key, request.app.state.settings.rstao_public_key_pem or None)
        except LegacyLicenseError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        expire_ts = float(payload.get("expire_ts", 0))
        if expire_ts <= _now_ts():
            raise HTTPException(status_code=400, detail="旧授权已过期")
        existing = db.query_one("SELECT * FROM legacy_licenses WHERE license_key = ?", (key,))
        if existing is None:
            db.execute(
                "INSERT INTO legacy_licenses (license_key, machine_code, payload) VALUES (?, ?, ?)",
                (key, str(payload.get("machine_code", "")), json.dumps(payload, ensure_ascii=False)),
            )
            existing = db.query_one("SELECT * FROM legacy_licenses WHERE license_key = ?", (key,))
        if existing is not None and existing["redeemed_by_user_id"] is not None and int(existing["redeemed_by_user_id"]) != int(user["id"]):
            raise HTTPException(status_code=409, detail="旧授权已绑定其他账号")
        plan, features = _plan_from_type(str(payload.get("type", "standard")), list(payload.get("features") or []))
        expires_at = datetime.fromtimestamp(expire_ts, tz=timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        ent_id = accounts.grant_entitlement(
            db,
            int(user["id"]),
            plan,
            features,
            expires_at,
            source="legacy_license_key",
            note="RSTao 旧签名授权迁移，机器码：" + str(payload.get("machine_code", "")),
            legacy_ref=key[:24] + "...",
        )
        db.execute(
            "UPDATE legacy_licenses SET redeemed_by_user_id = ?, redeemed_at = datetime('now') WHERE license_key = ?",
            (int(user["id"]), key),
        )
        legacy_ref = key[:24] + "..."
    else:
        raise HTTPException(status_code=400, detail="不支持的迁移类型")

    summary = accounts.entitlement_summary(db, int(user["id"]))
    accounts.audit(db, int(user["id"]), "legacy.redeem", int(user["id"]), {"kind": body.kind, "legacy_ref": legacy_ref, "created_account": False})
    tokens = accounts.issue_tokens(db, request.app.state.settings, user, None)
    if tokens is None:
        raise HTTPException(401, "请重新登录")
    return {
        "user": accounts.user_public(user),
        "account_created": False,
        "tokens": tokens,
        "entitlement": summary,
        "legacy": {"kind": body.kind, "ref": legacy_ref, "entitlement_id": ent_id, "license_type": str(payload.get("type")) if body.kind == "license_key" else None},
    }


@router.get("/import-status")
def import_status(db: Database = Depends(get_db)):
    codes = db.query_one("SELECT COUNT(*) AS n FROM legacy_codes")
    licenses = db.query_one("SELECT COUNT(*) AS n FROM legacy_licenses")
    return {
        "legacy_codes": int(codes["n"]) if codes else 0,
        "legacy_licenses": int(licenses["n"]) if licenses else 0,
    }
