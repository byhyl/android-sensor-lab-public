"""User applications and atomic administrator decisions."""

import json

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field

from . import rate_limit
from .db import features_json
from .deps import get_current_user, get_db, require_admin

router = APIRouter()
FEATURES = {"core", "calibration", "quality", "reports", "gnss_ppk", "ins_fusion"}


class Submission(BaseModel):
    features: list[str] = Field(min_length=1, max_length=6)
    purpose: str = Field(min_length=1, max_length=500)


class Decision(BaseModel):
    approved: bool
    reason: str = Field(default="", max_length=500)


@router.get("/v1/module-requests")
def own_requests(user=Depends(get_current_user), db=Depends(get_db)):
    rows = db.query_all(
        "SELECT id, feature, purpose, status, reason, created_at FROM module_requests WHERE user_id=? "
        "ORDER BY (status='pending') DESC, id DESC LIMIT 100", (user["id"],),
    )
    return {"requests": [dict(row) for row in rows]}


@router.post("/v1/module-requests")
def submit(body: Submission, request: Request, user=Depends(get_current_user), db=Depends(get_db)):
    rate_limit.enforce(db, request, "module-submit", 10, 300, identity=str(user["id"]))
    features = set(body.features)
    purpose = body.purpose.strip()
    if features - FEATURES or not purpose:
        raise HTTPException(400, "请选择有效模块并填写用途")
    with db.transaction() as conn:
        rows = conn.execute(
            "SELECT features FROM entitlements WHERE user_id=? AND revoked_at IS NULL "
            "AND (expires_at IS NULL OR expires_at>datetime('now'))", (user["id"],),
        )
        active = {feature for row in rows for feature in json.loads(row["features"])}
        if features & active:
            raise HTTPException(409, "所选模块已有权限，请刷新后重试")
        for feature in sorted(features):
            conn.execute(
                "INSERT INTO module_requests (user_id,feature,purpose) VALUES (?,?,?) "
                "ON CONFLICT(user_id,feature) WHERE status='pending' DO NOTHING",
                (user["id"], feature, purpose),
            )
    return {"ok": True}


@router.post("/v1/module-requests/{request_id}/withdraw")
def withdraw(request_id: int, user=Depends(get_current_user), db=Depends(get_db)):
    with db.transaction() as conn:
        changed = conn.execute(
            "UPDATE module_requests SET status='withdrawn' WHERE id=? AND user_id=? AND status='pending'",
            (request_id, user["id"]),
        ).rowcount
        if not changed:
            raise HTTPException(409, "申请不可撤回")
    return {"ok": True}


@router.get("/v1/admin/module-requests")
def admin_requests(admin=Depends(require_admin), db=Depends(get_db)):
    rows = db.query_all(
        "SELECT r.*,u.email FROM module_requests r JOIN users u ON u.id=r.user_id "
        "ORDER BY (r.status='pending') DESC,r.id DESC LIMIT 100",
    )
    return {"requests": [dict(row) for row in rows]}


@router.post("/v1/admin/module-requests/{request_id}/review")
def review(request_id: int, body: Decision, admin=Depends(require_admin), db=Depends(get_db)):
    reason = body.reason.strip()
    if not body.approved and not reason:
        raise HTTPException(400, "请填写拒绝原因")
    status = "approved" if body.approved else "rejected"
    with db.transaction() as conn:
        row = conn.execute("SELECT * FROM module_requests WHERE id=? AND status='pending'", (request_id,)).fetchone()
        if not row:
            raise HTTPException(409, "申请已处理或已撤回")
        if body.approved:
            conn.execute(
                "INSERT INTO entitlements (user_id,plan,features,source,note) VALUES (?,'standard',?,'module_request',?)",
                (row["user_id"], features_json([row["feature"]]), f"申请 #{request_id}"),
            )
        conn.execute(
            "UPDATE module_requests SET status=?,reason=?,reviewed_at=datetime('now') WHERE id=?",
            (status, reason, request_id),
        )
        conn.execute(
            "INSERT INTO audit_logs(actor_user_id,action,target_user_id,payload) VALUES (?,?,?,?)",
            (admin["id"], f"admin.module_{status}", row["user_id"],
             json.dumps({"request_id": request_id, "feature": row["feature"], "reason": reason}, ensure_ascii=False)),
        )
    return {"ok": True}
