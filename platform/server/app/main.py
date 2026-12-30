"""SensorLab platform API application factory."""

from __future__ import annotations

from pathlib import Path

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.staticfiles import StaticFiles

from . import accounts, admin_auth, module_requests
from .config import Settings
from .db import Database
from .entitlements import SigningKeys
from .routers import admin, auth, legacy, license, updates, users

API_VERSION = "0.1.0"


def _bootstrap_admin(settings: Settings, db: Database) -> None:
    email = (settings.admin_bootstrap_email or "").strip()
    password = settings.admin_bootstrap_password or ""
    if not email or not password:
        return
    existing = accounts.find_user_by_email(db, email)
    if existing is None:
        try:
            accounts.create_user(db, email, password, "管理员", role="admin")
        except ValueError:
            pass


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings()
    db = Database(settings.db_path)
    db.init_schema()
    keys = SigningKeys(settings.key_dir)
    keys.ensure()
    _bootstrap_admin(settings, db)

    app = FastAPI(
        title="SensorLab Platform API",
        version=API_VERSION,
        description="账号/授权/更新服务（PC 与 Android 共用账号；管理员在线授权，无支付）",
    )
    app.state.settings = settings
    app.state.db = db
    app.state.keys = keys
    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_methods=["*"],
        allow_headers=["*"],
    )
    for router in (auth.router, users.router, license.router, legacy.router, admin.router, admin_auth.router, module_requests.router, updates.router):
        app.include_router(router)

    admin_web = Path(__file__).resolve().parent.parent / "admin_web"
    if admin_web.exists():
        app.mount("/admin", StaticFiles(directory=str(admin_web), html=True), name="admin")

    @app.get("/health", tags=["system"])
    def health():
        return {"ok": True, "service": "sensorlab-platform", "api_version": API_VERSION}

    @app.get("/v1/system/info", tags=["system"])
    def system_info():
        return {
            "service": "sensorlab-platform",
            "api_version": API_VERSION,
            "capabilities": ["accounts", "devices", "entitlements", "legacy_rstao", "updates"],
            "license_model": "admin_grant_only",
        }

    return app


app = create_app()
