"""PC client unit tests (stdlib + pycryptodome)."""

from __future__ import annotations

import base64
import json
import time
from pathlib import Path

import pytest
from Crypto.Hash import SHA256
from Crypto.PublicKey import RSA
from Crypto.Signature import pss

from pc.app.entitlement import EntitlementError, verify_entitlement
from pc.app.session import device_identity


def _b64e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def _canonical(payload: dict) -> bytes:
    return json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def make_token(private_key, payload: dict) -> str:
    body = _canonical(payload)
    signature = pss.new(private_key, salt_bytes=32).sign(SHA256.new(body))
    return "sigv1." + _b64e(body) + "." + _b64e(signature)


@pytest.fixture()
def keypair():
    key = RSA.generate(2048)
    return key, key.publickey().export_key(format="PEM").decode("ascii")


def test_verify_entitlement_ok(keypair):
    key, public_pem = keypair
    payload = {
        "v": 1,
        "iss": "sensorlab",
        "sub": 7,
        "plan": "pro",
        "features": ["core", "gnss_ppk"],
        "device_id": 3,
        "platform": "pc",
        "iat": int(time.time()),
        "exp": int(time.time()) + 3600,
    }
    payload_out = verify_entitlement(make_token(key, payload), public_pem)
    assert payload_out["sub"] == 7
    assert payload_out["plan"] == "pro"


def test_verify_entitlement_expired(keypair):
    key, public_pem = keypair
    payload = {"v": 1, "iss": "sensorlab", "sub": 1, "plan": "standard", "features": [], "platform": "pc", "iat": 0, "exp": 1}
    with pytest.raises(EntitlementError):
        verify_entitlement(make_token(key, payload), public_pem)


def test_verify_entitlement_tampered(keypair):
    key, public_pem = keypair
    payload = {"v": 1, "iss": "sensorlab", "sub": 1, "plan": "standard", "features": [], "platform": "pc", "iat": int(time.time()), "exp": int(time.time()) + 3600}
    token = make_token(key, payload)
    prefix, body, sig = token.split(".")
    tampered = prefix + "." + _b64e(_canonical({**payload, "plan": "pro"})) + "." + sig
    with pytest.raises(EntitlementError):
        verify_entitlement(tampered, public_pem)


def test_device_identity_shape():
    identity = device_identity()
    assert identity["platform"] == "pc"
    assert len(identity["fingerprint_hash"]) == 64
    assert identity["name"]
