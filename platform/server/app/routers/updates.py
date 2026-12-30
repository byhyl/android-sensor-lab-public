"""Public update manifest endpoint (signed; artifacts live on OSS/CDN)."""

from __future__ import annotations

from fastapi import APIRouter, Depends

from ..db import Database
from ..deps import get_db

router = APIRouter(prefix="/v1/updates", tags=["updates"])


def _version_tuple(text: str) -> tuple:
    parts = []
    for piece in (text or "0").strip().lstrip("vV").split("."):
        digits = "".join(ch for ch in piece if ch.isdigit())
        parts.append(int(digits) if digits else 0)
    return tuple(parts)


@router.get("/latest")
def latest(platform: str = "windows", channel: str = "stable", current_version: str = "", db: Database = Depends(get_db)):
    rows = db.query_all(
        "SELECT * FROM updates WHERE platform = ? AND channel = ? ORDER BY published_at DESC LIMIT 20",
        (platform, channel),
    )
    if not rows:
        return {"update_available": False, "latest": None}
    rows.sort(key=lambda row: _version_tuple(row["version"]), reverse=True)
    best = rows[0]
    available = not current_version or _version_tuple(best["version"]) > _version_tuple(current_version)
    return {
        "update_available": available,
        "latest": {
            "version": best["version"],
            "url": best["url"],
            "sha256": best["sha256"],
            "notes": best["notes"],
            "signature": best["signature"],
            "published_at": best["published_at"],
            "platform": best["platform"],
            "channel": best["channel"],
        },
    }
