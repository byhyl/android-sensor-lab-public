"""Admin CLI for the SensorLab platform.

Examples:
    python -m app.cli create-admin --email admin@example.com --password secret123
    python -m app.cli grant --email user@example.com --plan standard --features core,calibration --days 365
    python -m app.cli import-rstao --db C:/path/to/activation.db
    python -m app.cli publish-update --version 1.0.1 --url https://oss.example/app.exe --sha256 ...
"""

from __future__ import annotations

import argparse
import sys
from datetime import timedelta
from pathlib import Path

from . import accounts
from .config import Settings
from .db import Database
from .entitlements import SigningKeys
from .security import hash_password
from .legacy_rstao import import_rstao_activation_db


def _settings(args) -> Settings:
    settings = Settings()
    if getattr(args, "data_dir", None):
        settings = Settings(data_dir=Path(args.data_dir))
    return settings


def _db(settings: Settings) -> Database:
    db = Database(settings.db_path)
    db.init_schema()
    return db


def cmd_init_db(args) -> int:
    settings = _settings(args)
    _db(settings)
    SigningKeys(settings.key_dir).ensure()
    print("data_dir:", settings.data_dir)
    print("db_path :", settings.db_path)
    print("key_dir :", settings.key_dir)
    return 0


def cmd_create_admin(args) -> int:
    settings = _settings(args)
    db = _db(settings)
    user = accounts.find_user_by_email(db, args.email)
    if user is None:
        user = accounts.create_user(db, args.email, args.password, args.display_name or "管理员", role="admin")
        print("created admin:", user["email"], "id=", user["id"])
    else:
        db.execute("UPDATE users SET role = 'admin', updated_at = datetime('now') WHERE id = ?", (user["id"],))
        print("promoted existing user to admin:", args.email)
    return 0


def cmd_grant(args) -> int:
    settings = _settings(args)
    db = _db(settings)
    user = accounts.find_user_by_email(db, args.email)
    if user is None:
        print("user not found:", args.email, file=sys.stderr)
        return 2
    expires_at = None
    if args.days is not None:
        expires_at = accounts.iso(accounts.utc_now() + timedelta(days=int(args.days)))
    features = [item.strip() for item in (args.features or "").split(",") if item.strip()]
    ent_id = accounts.grant_entitlement(
        db,
        int(user["id"]),
        args.plan,
        features,
        expires_at,
        source="admin_cli",
        note=args.note or "",
    )
    accounts.audit(db, None, "admin_cli.grant", int(user["id"]), {"plan": args.plan, "features": features, "expires_at": expires_at})
    print("granted entitlement", ent_id, "user_id=", user["id"], "plan=", args.plan, "expires_at=", expires_at)
    return 0


def cmd_list_users(args) -> int:
    settings = _settings(args)
    db = _db(settings)
    rows = db.query_all("SELECT id, email, role, created_at FROM users ORDER BY id DESC LIMIT 100")
    for row in rows:
        print(row["id"], row["email"], row["role"], row["created_at"])
    return 0


def cmd_import_rstao(args) -> int:
    settings = _settings(args)
    db = _db(settings)
    stats = import_rstao_activation_db(Path(args.db), db, settings.rstao_public_key_pem or None)
    print("import stats:", stats)
    return 0


def cmd_publish_update(args) -> int:
    settings = _settings(args)
    db = _db(settings)
    keys = SigningKeys(settings.key_dir)
    keys.ensure()
    published_at = accounts.iso(accounts.utc_now())
    manifest = {
        "platform": args.platform,
        "channel": args.channel,
        "version": args.version,
        "url": args.url,
        "sha256": args.sha256.lower(),
        "notes": args.notes or "",
        "published_at": published_at,
    }
    signature = keys.sign_blob(manifest)
    db.execute(
        "INSERT INTO updates (platform, channel, version, url, sha256, notes, signature, published_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
        "ON CONFLICT(platform, channel, version) DO UPDATE SET url = excluded.url, sha256 = excluded.sha256, "
        "notes = excluded.notes, signature = excluded.signature, published_at = excluded.published_at",
        (args.platform, args.channel, args.version, args.url, args.sha256.lower(), args.notes or "", signature, published_at),
    )
    print("published", args.version, "signature:", signature[:48], "...")
    return 0


def cmd_reset_password(args) -> int:
    settings = _settings(args)
    db = _db(settings)
    user = accounts.find_user_by_email(db, args.email)
    if user is None:
        print("user not found:", args.email, file=sys.stderr)
        return 2
    if len(args.password) < 8:
        print("password too short (>= 8 chars)", file=sys.stderr)
        return 2
    db.execute(
        "UPDATE users SET password_hash = ?, updated_at = datetime('now') WHERE id = ?",
        (hash_password(args.password), int(user["id"])),
    )
    db.execute("UPDATE refresh_tokens SET revoked_at = datetime('now') WHERE user_id = ? AND revoked_at IS NULL", (int(user["id"]),))
    print("password reset for", user["email"])
    return 0


def cmd_show_public_key(args) -> int:
    settings = _settings(args)
    keys = SigningKeys(settings.key_dir)
    keys.ensure()
    print(keys.public_pem())
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="SensorLab platform admin CLI")
    parser.add_argument("--data-dir", default=None, help="override data directory")
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("init-db")
    p.set_defaults(func=cmd_init_db)

    p = sub.add_parser("create-admin")
    p.add_argument("--email", required=True)
    p.add_argument("--password", required=True)
    p.add_argument("--display-name", default="")
    p.set_defaults(func=cmd_create_admin)

    p = sub.add_parser("grant")
    p.add_argument("--email", required=True)
    p.add_argument("--plan", default="standard")
    p.add_argument("--features", default="core,calibration,quality,reports")
    p.add_argument("--days", type=int, default=365)
    p.add_argument("--note", default="")
    p.set_defaults(func=cmd_grant)

    p = sub.add_parser("list-users")
    p.set_defaults(func=cmd_list_users)

    p = sub.add_parser("import-rstao")
    p.add_argument("--db", required=True)
    p.set_defaults(func=cmd_import_rstao)

    p = sub.add_parser("publish-update")
    p.add_argument("--platform", default="windows")
    p.add_argument("--channel", default="stable")
    p.add_argument("--version", required=True)
    p.add_argument("--url", required=True)
    p.add_argument("--sha256", required=True)
    p.add_argument("--notes", default="")
    p.set_defaults(func=cmd_publish_update)

    p = sub.add_parser("reset-password")
    p.add_argument("--email", required=True)
    p.add_argument("--password", required=True)
    p.set_defaults(func=cmd_reset_password)

    p = sub.add_parser("show-public-key")
    p.set_defaults(func=cmd_show_public_key)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.command == "publish-update":
        pass
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
