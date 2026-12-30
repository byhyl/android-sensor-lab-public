"""Entitlement validation: issues a signed, offline-verifiable entitlement token."""

from __future__ import annotations

import time

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import PlainTextResponse

from .. import accounts
from ..db import Database
from ..deps import get_current_user, get_db
from ..schemas import LicenseValidateRequest

router = APIRouter(prefix="/v1/license", tags=["license"])

PLANS = [
    {
        "id": "offline",
        "name": "离线版",
        "features": ["core"],
        "description": "仅本地采集与基础浏览，无账号/云能力",
    },
    {
        "id": "standard",
        "name": "标准版",
        "features": ["core", "calibration", "quality", "reports"],
        "description": "PC 端后处理基础能力",
    },
    {
        "id": "pro",
        "name": "专业版",
        "features": ["core", "calibration", "quality", "reports", "gnss_ppk", "ins_fusion"],
        "description": "含 GNSS/INS 后处理与完整标定链路",
    },
]


@router.get("/plans")
def plans():
    return {"plans": PLANS}


@router.get("/public-key", response_class=PlainTextResponse)
def public_key(request: Request):
    return request.app.state.keys.public_pem()


@router.post("/validate")
def validate(
    body: LicenseValidateRequest,
    request: Request,
    user: dict = Depends(get_current_user),
    db: Database = Depends(get_db),
):
    summary = accounts.entitlement_summary(db, int(user["id"]))
    if not summary["licensed"]:
        raise HTTPException(status_code=403, detail="账号尚未获得授权")
    device_id = body.device_id
    if device_id is not None:
        device = db.query_one(
            "SELECT * FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
            (device_id, int(user["id"])),
        )
        if device is None:
            raise HTTPException(status_code=400, detail="设备未注册或已被解绑")
    now = int(time.time())
    ttl = int(request.app.state.settings.entitlement_ttl_days) * 86400
    payload = {
        "v": 1,
        "iss": "sensorlab",
        "sub": int(user["id"]),
        "email": user["email"],
        "plan": summary["plan"],
        "features": summary["features"],
        "device_id": device_id,
        "platform": body.platform,
        "app_version": body.app_version,
        "iat": now,
        "exp": now + ttl,
    }
    token = request.app.state.keys.sign_blob(payload)
    accounts.audit(db, int(user["id"]), "license.validate", int(user["id"]), {"device_id": device_id, "plan": summary["plan"]})
    return {
        "valid": True,
        "entitlement": token,
        "plan": summary["plan"],
        "features": summary["features"],
        "expires_at": summary["expires_at"],
        "offline_grace_days": int(request.app.state.settings.entitlement_ttl_days),
    }
