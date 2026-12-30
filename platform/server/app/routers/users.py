"""Current-user profile and device management."""

from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException

from .. import accounts
from ..db import Database
from ..deps import get_current_user, get_db
from ..schemas import DeviceRegisterRequest

router = APIRouter(prefix="/v1", tags=["account"])


@router.get("/me")
def me(user: dict = Depends(get_current_user), db: Database = Depends(get_db)):
    devices = db.query_all(
        "SELECT * FROM devices WHERE user_id = ? AND revoked_at IS NULL ORDER BY last_seen_at DESC",
        (int(user["id"]),),
    )
    return {
        "user": accounts.user_public(user),
        "entitlement": accounts.entitlement_summary(db, int(user["id"])),
        "devices": [accounts.device_public(row) for row in devices],
    }


@router.get("/devices")
def list_devices(user: dict = Depends(get_current_user), db: Database = Depends(get_db)):
    devices = db.query_all(
        "SELECT * FROM devices WHERE user_id = ? ORDER BY created_at DESC", (int(user["id"]),)
    )
    return {"devices": [accounts.device_public(row) for row in devices]}


@router.post("/devices")
def register_device(
    body: DeviceRegisterRequest,
    user: dict = Depends(get_current_user),
    db: Database = Depends(get_db),
):
    try:
        device_id = accounts.upsert_device(db, int(user["id"]), body.device)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    row = db.query_one("SELECT * FROM devices WHERE id = ?", (device_id,))
    return {"device": accounts.device_public(row) if row is not None else {"id": device_id}}


@router.delete("/devices/{device_id}")
def revoke_device(
    device_id: int,
    user: dict = Depends(get_current_user),
    db: Database = Depends(get_db),
):
    row = db.query_one("SELECT * FROM devices WHERE id = ? AND user_id = ?", (device_id, int(user["id"])))
    if row is None:
        raise HTTPException(status_code=404, detail="设备不存在")
    db.execute("UPDATE devices SET revoked_at = datetime('now') WHERE id = ?", (device_id,))
    accounts.audit(db, int(user["id"]), "device.revoke", int(user["id"]), {"device_id": device_id})
    return {"ok": True}
