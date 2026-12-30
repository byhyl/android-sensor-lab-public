"""Integration tests for the account/license MVP (no external HTTP libraries)."""

from __future__ import annotations

import base64
import json
import socket
import sqlite3
import threading
import time
import urllib.error
import uuid
import urllib.request
from pathlib import Path

import pytest
import uvicorn
from Crypto.Hash import SHA256
from Crypto.PublicKey import RSA
from Crypto.Signature import pkcs1_15

from app import registration
from app.config import Settings
from app.entitlements import SigningKeys
from app.main import create_app


def _b64e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def make_rstao_license(private_key_pem: str, payload: dict) -> str:
    body = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    signature = pkcs1_15.new(RSA.import_key(private_key_pem)).sign(SHA256.new(body))
    return "RSTAO-LIC-v2." + _b64e(body) + "." + _b64e(signature)


def free_port() -> int:
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


@pytest.fixture(scope="function")
def workdir():
    base = Path(__file__).resolve().parent / "_work"
    base.mkdir(parents=True, exist_ok=True)
    path = base / uuid.uuid4().hex
    path.mkdir()
    yield path


@pytest.fixture(autouse=True)
def mailbox(monkeypatch):
    messages = {}
    monkeypatch.setattr(registration, "deliver", lambda email, code, purpose: messages.update({email: code}))
    return messages


@pytest.fixture(scope="function")
def server(workdir):
    settings = Settings(data_dir=workdir)
    settings.admin_bootstrap_email = "admin@test.local"
    settings.admin_bootstrap_password = "admin-password-123"
    rstao_key = RSA.generate(2048)
    settings.rstao_public_key_pem = rstao_key.publickey().export_key(format="PEM").decode("ascii")
    (workdir / "rstao_test_private.pem").write_bytes(rstao_key.export_key(format="PEM"))

    app = create_app(settings)
    port = free_port()
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="critical")
    srv = uvicorn.Server(config)
    thread = threading.Thread(target=srv.run, daemon=True)
    thread.start()
    deadline = time.time() + 15
    while not srv.started and time.time() < deadline:
        time.sleep(0.05)
    if not srv.started:
        raise RuntimeError("server did not start")
    yield f"http://127.0.0.1:{port}", settings, app
    srv.should_exit = True
    thread.join(timeout=10)


def api(base: str, method: str, path: str, body: dict | None = None, token: str | None = None):
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(base + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8")
        try:
            payload = json.loads(raw)
        except Exception:
            payload = {"raw": raw}
        return exc.code, payload


def register(base: str, email: str, mailbox, password: str = "password-123"):
    assert api(base, "POST", "/v1/auth/register/email-code", {"email": email})[0] == 200
    status, data = api(base, "POST", "/v1/auth/register", {
        "email": email, "password": password, "display_name": "Tester", "email_code": mailbox[email],
    })
    assert status == 200, data
    return data


def login(base: str, email: str, password: str = "password-123"):
    status, data = api(base, "POST", "/v1/auth/login", {"email": email, "password": password})
    assert status == 200, data
    return data


def admin_login(base, email="admin@test.local", password="admin-password-123"):
    return api(base, "POST", "/v1/admin/auth/login", {
        "email": email, "password": password,
    })


def admin_token_for(base):
    status, data = admin_login(base)
    assert status == 200, data
    return data["access_token"]


def test_health_and_register_login(server, mailbox):
    base, settings, app = server
    status, data = api(base, "GET", "/health")
    assert status == 200 and data["ok"] is True

    status, data = api(base, "POST", "/v1/auth/register", {"email": "bad-email", "password": "password-123"})
    assert status == 400

    user = register(base, "user1@test.local", mailbox)
    token = user["tokens"]["access_token"]
    assert user["user"]["email"] == "user1@test.local"

    status, duplicated = api(base, "POST", "/v1/auth/register", {"email": "user1@test.local", "password": "password-123"})
    assert status == 400

    status, data = api(base, "POST", "/v1/auth/login", {"email": "user1@test.local", "password": "password-123"})
    assert status == 200
    refresh = data["tokens"]["refresh_token"]

    status, data = api(base, "GET", "/v1/me", token=token)
    assert status == 200
    assert data["user"]["email"] == "user1@test.local"
    assert data["entitlement"]["licensed"] is False
    assert data["devices"] == []

    status, data = api(base, "POST", "/v1/auth/refresh", {"refresh_token": refresh})
    assert status == 200
    token = data["tokens"]["access_token"]
    status, data = api(base, "POST", "/v1/auth/logout", {"refresh_token": refresh})
    assert status == 200
    status, data = api(base, "POST", "/v1/auth/refresh", {"refresh_token": refresh})
    assert status == 401
    assert token

    # password change revokes sessions and allows login with the new password
    status, data = api(base, "POST", "/v1/auth/change-password", {"old_password": "password-123", "new_password": "new-password-456"}, token=token)
    assert status == 200
    status, data = api(base, "POST", "/v1/auth/login", {"email": "user1@test.local", "password": "password-123"})
    assert status == 401
    login(base, "user1@test.local", "new-password-456")


def test_admin_grant_and_entitlement(server, mailbox):
    base, settings, app = server
    register(base, "user2@test.local", mailbox)
    user_login = login(base, "user2@test.local")
    user_token = user_login["tokens"]["access_token"]

    admin_token = admin_token_for(base)

    status, data = api(base, "GET", "/v1/admin/users", token=user_token)
    assert status == 401

    status, data = api(base, "POST", "/v1/license/validate", {"platform": "pc", "app_version": "0.1.0"}, token=user_token)
    assert status == 403

    status, data = api(base, "POST", "/v1/devices", {"device": {"name": "Workstation", "platform": "pc", "fingerprint_hash": "pc-fp-1"}}, token=user_token)
    assert status == 200
    device_id = data["device"]["id"]

    status, data = api(base, "GET", "/v1/me", token=user_token)
    user_id = data["user"]["id"]

    status, data = api(
        base,
        "POST",
        f"/v1/admin/users/{user_id}/grant",
        {"plan": "pro", "features": ["core", "calibration", "gnss_ppk"], "note": "内测授权"},
        token=admin_token,
    )
    assert status == 200, data
    assert data["entitlement"]["licensed"] is True

    status, data = api(
        base,
        "POST",
        "/v1/license/validate",
        {"device_id": device_id, "platform": "pc", "app_version": "0.1.0"},
        token=user_token,
    )
    assert status == 200, data
    assert data["valid"] is True
    assert data["plan"] == "pro"
    assert "gnss_ppk" in data["features"]

    public_pem = (Path(settings.key_dir) / "entitlement_public.pem").read_text(encoding="ascii")
    payload = SigningKeys.verify_blob(data["entitlement"], public_pem)
    assert payload["sub"] == user_id
    assert payload["device_id"] == device_id
    assert payload["plan"] == "pro"

    status, data = api(base, "POST", f"/v1/admin/users/{user_id}/revoke", {"reason": "test"}, token=admin_token)
    assert status == 200
    status, data = api(base, "POST", "/v1/license/validate", {"platform": "pc"}, token=user_token)
    assert status == 403


def test_update_manifest(server):
    base, settings, app = server
    admin_token = admin_token_for(base)
    status, body = api(
        base,
        "POST",
        "/v1/admin/updates",
        {
            "platform": "windows",
            "channel": "stable",
            "version": "1.2.0",
            "url": "https://oss.example/sensorlab-1.2.0-setup.exe",
            "sha256": "a" * 64,
            "notes": "UI V2",
        },
        token=admin_token,
    )
    assert status == 200, body
    signature = body["signature"]

    status, data = api(base, "GET", "/v1/updates/latest?platform=windows&channel=stable&current_version=1.1.0")
    assert status == 200
    assert data["update_available"] is True
    assert data["latest"]["version"] == "1.2.0"
    assert data["latest"]["signature"] == signature
    public_pem = (Path(settings.key_dir) / "entitlement_public.pem").read_text(encoding="ascii")
    payload = SigningKeys.verify_blob(signature, public_pem)
    assert payload["version"] == "1.2.0"

    status, data = api(base, "GET", "/v1/updates/latest?platform=windows&channel=stable&current_version=1.2.0")
    assert data["update_available"] is False


def test_legacy_activation_code_and_license(server, mailbox):
    base, settings, app = server
    assert api(base, "POST", "/v1/legacy/redeem", {
        "kind": "activation_code", "secret": "rstao-code-001",
        "email": "legacy1@test.local", "password": "password-123",
    })[0] == 401
    for email in ("legacy1@test.local", "legacy2@test.local", "legacy3@test.local"):
        register(base, email, mailbox)
    db = app.state.db
    db.execute(
        "INSERT INTO legacy_codes (code, license_type, max_activations, expire_days, is_active, notes) VALUES (?, ?, ?, ?, ?, ?)",
        ("RSTAO-CODE-001", "pro", 2, 365, 1, "legacy test"),
    )
    status, data = api(
        base,
        "POST",
        "/v1/legacy/redeem",
        {
            "kind": "activation_code",
            "secret": "rstao-code-001",
            "email": "legacy1@test.local",
            "password": "password-123",
            "display_name": "Legacy One",
        },
    )
    assert status == 200, data
    assert data["account_created"] is False
    assert data["entitlement"]["licensed"] is True
    token = data["tokens"]["access_token"]
    status, me = api(base, "GET", "/v1/me", token=token)
    assert status == 200 and me["entitlement"]["plan"] == "pro"

    private_pem = (Path(settings.data_dir) / "rstao_test_private.pem").read_text(encoding="ascii")
    payload = {
        "version": 2,
        "issued_at": int(time.time()),
        "machine_code": "abcd1234abcd1234",
        "expire_ts": time.time() + 86400 * 30,
        "type": "pro",
        "features": ["core", "gnss_ppk"],
    }
    license_key = make_rstao_license(private_pem, payload)
    status, data = api(
        base,
        "POST",
        "/v1/legacy/redeem",
        {
            "kind": "license_key",
            "secret": license_key,
            "email": "legacy2@test.local",
            "password": "password-123",
            "display_name": "Legacy Two",
        },
    )
    assert status == 200, data
    assert data["entitlement"]["licensed"] is True
    assert "gnss_ppk" in data["entitlement"]["features"]

    status, data = api(
        base,
        "POST",
        "/v1/legacy/redeem",
        {"kind": "license_key", "secret": license_key, "email": "legacy3@test.local", "password": "password-123"},
    )
    assert status == 409

    status, data = api(base, "GET", "/v1/legacy/import-status")
    assert status == 200 and data["legacy_codes"] == 1 and data["legacy_licenses"] == 1


def test_rstao_db_import(server, workdir, mailbox):
    base, settings, app = server
    source = workdir / "legacy_source.db"
    conn = sqlite3.connect(source)
    conn.executescript(
        """
        CREATE TABLE activation_codes (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            code TEXT UNIQUE NOT NULL,
            license_type TEXT NOT NULL DEFAULT 'permanent',
            max_activations INTEGER NOT NULL DEFAULT 1,
            current_activations INTEGER NOT NULL DEFAULT 0,
            expire_days INTEGER DEFAULT NULL,
            expire_date TEXT DEFAULT NULL,
            is_active INTEGER NOT NULL DEFAULT 1,
            created_at TEXT NOT NULL DEFAULT (datetime('now')),
            notes TEXT DEFAULT ''
        );
        CREATE TABLE activation_records (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            activation_code TEXT NOT NULL,
            device_fingerprint TEXT NOT NULL,
            machine_code_hash TEXT NOT NULL,
            license_key TEXT NOT NULL,
            activated_at TEXT NOT NULL DEFAULT (datetime('now')),
            ip_address TEXT DEFAULT ''
        );
        """
    )
    private_pem = (Path(settings.data_dir) / "rstao_test_private.pem").read_text(encoding="ascii")
    license_payload = {
        "version": 2,
        "issued_at": int(time.time()),
        "machine_code": "efgh5678efgh5678",
        "expire_ts": time.time() + 86400 * 90,
        "type": "standard",
        "features": ["core"],
    }
    license_key = make_rstao_license(private_pem, license_payload)
    conn.execute(
        "INSERT INTO activation_codes (code, license_type, max_activations, expire_days, is_active, notes) VALUES (?, ?, ?, ?, ?, ?)",
        ("RSTAO-CODE-002", "standard", 1, 30, 1, "import test"),
    )
    conn.execute(
        "INSERT INTO activation_records (activation_code, device_fingerprint, machine_code_hash, license_key) VALUES (?, ?, ?, ?)",
        ("RSTAO-CODE-002", "legacy-fp", "hash", license_key),
    )
    conn.commit()
    conn.close()

    admin_token = admin_token_for(base)
    status, data = api(base, "POST", "/v1/admin/import-rstao", {"path": str(source)}, token=admin_token)
    assert status == 200, data
    stats = data["stats"]
    assert stats["codes"] >= 1 and stats["licenses"] >= 1

    status, data = api(base, "GET", "/v1/legacy/import-status")
    assert data["legacy_codes"] >= 1
    assert data["legacy_licenses"] >= 1

    register(base, "legacy4@test.local", mailbox)
    status, data = api(
        base,
        "POST",
        "/v1/legacy/redeem",
        {"kind": "activation_code", "secret": "RSTAO-CODE-002", "email": "legacy4@test.local", "password": "password-123"},
    )
    assert status == 200, data


def test_admin_console_management(server):
    base, settings, app = server
    admin_token = admin_token_for(base)

    # static admin console is served
    with urllib.request.urlopen(base + "/admin/", timeout=10) as resp:
        html = resp.read().decode("utf-8")
    assert resp.status == 200
    assert "SensorLab" in html and "账号与授权管理" in html

    # stats
    status, stats = api(base, "GET", "/v1/admin/stats", token=admin_token)
    assert status == 200, stats
    assert stats["users"] >= 1 and stats["admins"] >= 1
    assert "active_devices" in stats and "recent_audit" in stats

    # create user
    status, data = api(
        base,
        "POST",
        "/v1/admin/users",
        {"email": "managed@test.local", "password": "managed-pass-123", "display_name": "Managed User"},
        token=admin_token,
    )
    assert status == 200, data
    managed_id = data["user"]["id"]
    assert data["user"]["devices_count"] == 0
    status, data = api(
        base,
        "POST",
        "/v1/admin/users",
        {"email": "managed@test.local", "password": "managed-pass-123"},
        token=admin_token,
    )
    assert status == 400

    # normal user cannot access admin API
    managed_login = login(base, "managed@test.local", "managed-pass-123")
    managed_token = managed_login["tokens"]["access_token"]
    status, _ = api(base, "GET", "/v1/admin/users", token=managed_token)
    assert status == 401

    # grant + reset password
    status, data = api(
        base,
        "POST",
        f"/v1/admin/users/{managed_id}/grant",
        {"plan": "standard", "features": ["core", "quality"], "note": "console test"},
        token=admin_token,
    )
    assert status == 200 and data["entitlement"]["licensed"] is True
    status, data = api(
        base, "POST", f"/v1/admin/users/{managed_id}/reset-password", {"new_password": "managed-new-456"}, token=admin_token
    )
    assert status == 200
    status, _ = api(base, "POST", "/v1/auth/login", {"email": "managed@test.local", "password": "managed-pass-123"})
    assert status == 401
    login(base, "managed@test.local", "managed-new-456")

    # disable -> login fails, enable -> login works
    status, data = api(base, "POST", f"/v1/admin/users/{managed_id}/disable", {"disabled": True, "reason": "test"}, token=admin_token)
    assert status == 200
    status, _ = api(base, "POST", "/v1/auth/login", {"email": "managed@test.local", "password": "managed-new-456"})
    assert status in (401, 403)
    status, data = api(base, "POST", f"/v1/admin/users/{managed_id}/disable", {"disabled": False}, token=admin_token)
    assert status == 200
    login(base, "managed@test.local", "managed-new-456")

    # role changes
    status, data = api(base, "POST", f"/v1/admin/users/{managed_id}/role", {"role": "admin"}, token=admin_token)
    assert status == 200
    status, data = api(base, "POST", f"/v1/admin/users/{managed_id}/role", {"role": "user"}, token=admin_token)
    assert status == 200

    # devices list + unbind
    managed_login = login(base, "managed@test.local", "managed-new-456")
    managed_token = managed_login["tokens"]["access_token"]
    status, data = api(
        base,
        "POST",
        "/v1/devices",
        {"device": {"name": "Managed PC", "platform": "pc", "fingerprint_hash": "managed-pc-fp"}},
        token=managed_token,
    )
    assert status == 200
    device_id = data["device"]["id"]
    status, data = api(base, "GET", "/v1/admin/devices", token=admin_token)
    assert status == 200
    assert any(row["id"] == device_id and row["user_email"] == "managed@test.local" for row in data["devices"])
    status, data = api(base, "DELETE", f"/v1/admin/devices/{device_id}", token=admin_token)
    assert status == 200
    status, me = api(base, "GET", "/v1/me", token=managed_token)
    assert all(device["id"] != device_id or device["revoked"] for device in me["devices"])

    # user detail + audit + delete
    status, detail = api(base, "GET", f"/v1/admin/users/{managed_id}", token=admin_token)
    assert status == 200 and detail["user"]["email"] == "managed@test.local"
    status, logs = api(base, "GET", "/v1/admin/audit", token=admin_token)
    assert status == 200
    actions = [row["action"] for row in logs["logs"]]
    assert "admin.create_user" in actions and "admin.revoke_device" in actions
    status, data = api(base, "DELETE", f"/v1/admin/users/{managed_id}", token=admin_token)
    assert status == 200
    status, _ = api(base, "GET", f"/v1/admin/users/{managed_id}", token=admin_token)
    assert status == 404


def test_registration_retry_and_auth_rate_limit(server, mailbox):
    base, settings, app = server
    email = "ratelimit1@test.local"
    body = {"email": email, "password": "password-123"}
    assert api(base, "POST", "/v1/auth/register", body)[0] == 400
    assert api(base, "POST", "/v1/auth/register/email-code", {"email": email})[0] == 200
    assert api(base, "POST", "/v1/auth/register/email-code", {"email": email})[0] == 429
    good_code = mailbox[email]
    wrong_code = f"{(int(good_code) + 1) % 1000000:06d}"
    for _ in range(5):
        assert api(base, "POST", "/v1/auth/register", {**body, "email_code": wrong_code})[0] == 400
    assert api(base, "POST", "/v1/auth/register", {**body, "email_code": good_code})[0] == 400

    settings.auth_rate_limit = 3
    for _ in range(3):
        assert api(base, "POST", "/v1/auth/login", {"email": email, "password": "wrong-password"})[0] == 401
    assert api(base, "POST", "/v1/auth/login", {"email": email, "password": "wrong-password"})[0] == 429


def test_module_review_and_admin_session(server, mailbox):
    base, _, _ = server
    registered = register(base, "modules@test.local", mailbox)
    other = register(base, "other@test.local", mailbox)["tokens"]["access_token"]
    user_id = registered["user"]["id"]
    user = registered["tokens"]["access_token"]
    ordinary_admin = login(base, "admin@test.local", "admin-password-123")["tokens"]["access_token"]
    assert api(base, "GET", "/v1/admin/module-requests", token=ordinary_admin)[0] == 401
    assert admin_login(base, password="wrong-password")[0] == 401
    assert admin_login(base, "modules@test.local", "password-123")[0] == 401
    admin = admin_token_for(base)
    assert api(base, "GET", "/v1/me", token=admin)[0] == 401

    path = "/v1/module-requests"
    payload = {"features": ["ins_fusion", "gnss_ppk", "reports"], "purpose": "现场采集"}
    assert api(base, "POST", path, payload, user)[0] == 200
    assert api(base, "POST", path, payload, user)[0] == 200
    items = api(base, "GET", path, token=user)[1]["requests"]
    assert len(items) == 3
    ids = {item["feature"]: item["id"] for item in items}
    withdraw = f"{path}/{ids['reports']}/withdraw"
    assert api(base, "POST", withdraw, token=other)[0] == 409
    assert api(base, "POST", withdraw, token=user)[0] == 200
    review_root = "/v1/admin/module-requests"
    assert api(base, "POST", f"{review_root}/{ids['ins_fusion']}/review", {"approved": True}, admin)[0] == 200
    reject = f"{review_root}/{ids['gnss_ppk']}/review"
    assert api(base, "POST", reject, {"approved": False}, admin)[0] == 400
    assert api(base, "POST", reject, {"approved": False, "reason": "请补充需求"}, admin)[0] == 200
    assert api(base, "POST", reject, {"approved": True}, admin)[0] == 409
    assert api(base, "GET", "/v1/me", token=user)[1]["entitlement"]["features"] == ["ins_fusion"]
    assert api(base, "POST", f"/v1/admin/users/{user_id}/grant",
               {"features": ["quality"], "replace": True}, admin)[0] == 200
    assert api(base, "GET", "/v1/me", token=user)[1]["entitlement"]["features"] == ["quality"]
    assert api(base, "POST", "/v1/admin/auth/logout", token=admin)[0] == 200
    assert api(base, "GET", review_root, token=admin)[0] == 401



def test_password_reset_revokes_old_sessions(server, mailbox):
    base, _, _ = server
    email = "recover@test.local"
    old = register(base, email, mailbox)["tokens"]
    assert api(base, "POST", "/v1/auth/password-reset/email-code", {"email": email})[0] == 200
    reset = {"email": email, "password": "new-password-123", "email_code": mailbox[email]}
    assert api(base, "POST", "/v1/auth/password-reset", reset)[0] == 200
    assert api(base, "POST", "/v1/auth/password-reset", reset)[0] == 400
    assert api(base, "GET", "/v1/me", token=old["access_token"])[0] == 401
    assert api(base, "POST", "/v1/auth/refresh", {"refresh_token": old["refresh_token"]})[0] == 401
    assert api(base, "POST", "/v1/auth/login", {"email": email, "password": "password-123"})[0] == 401
    new = login(base, email, "new-password-123")["tokens"]
    assert api(base, "GET", "/v1/me", token=new["access_token"])[0] == 200
