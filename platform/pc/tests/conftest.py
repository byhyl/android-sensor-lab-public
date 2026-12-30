"""Shared pytest fixtures for the PC client tests."""

from __future__ import annotations

import uuid
from pathlib import Path

import pytest


@pytest.fixture()
def workdir():
    base = Path(__file__).resolve().parents[2] / "_pc_test_work"
    base.mkdir(parents=True, exist_ok=True)
    path = base / uuid.uuid4().hex
    path.mkdir()
    yield path
