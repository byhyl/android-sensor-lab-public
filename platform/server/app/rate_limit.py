"""Small SQLite-backed rate limiter for auth/register endpoints.

SQLite is the only shared store across uvicorn workers, so limits are enforced
globally instead of per-process. Each event is a row; old rows are pruned on
every check. This is deliberately simple for the MVP.
"""

from __future__ import annotations

from datetime import timedelta

from fastapi import HTTPException, Request

from . import accounts
from .db import Database


def client_ip(request: Request) -> str:
    if request.client is not None and request.client.host:
        return request.client.host[:64]
    return "unknown"


def enforce(
    db: Database,
    request: Request,
    bucket_name: str,
    limit: int,
    window_seconds: int,
    detail: str = "操作过于频繁，请稍后再试",
    *, identity: str | None = None,
) -> None:
    """Count recent events for one bucket and record the current attempt.

    Raises HTTP 429 when the bucket already reached the limit.
    """
    limit = max(1, int(limit))
    window = max(1, int(window_seconds))
    now = accounts.utc_now()
    cutoff = accounts.iso(now - timedelta(seconds=window))
    bucket = bucket_name + ":" + (identity if identity is not None else client_ip(request))
    with db.transaction() as conn:
        conn.execute("DELETE FROM rate_limit_events WHERE created_at < ?", (accounts.iso(now - timedelta(days=1)),))
        count = conn.execute(
            "SELECT COUNT(*) FROM rate_limit_events WHERE bucket = ? AND created_at >= ?",
            (bucket, cutoff),
        ).fetchone()[0]
        if count >= limit:
            raise HTTPException(status_code=429, detail=detail, headers={"Retry-After": str(window)})
        conn.execute("INSERT INTO rate_limit_events (bucket) VALUES (?)", (bucket,))
