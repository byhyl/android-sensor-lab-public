import json

import pytest

from pc.app import config


@pytest.mark.parametrize("stored,expected", [
    ("https://legacy.example.invalid/", "https://api.example.invalid"),
    ("https://login.example.test", "https://login.example.test"),
    ("http://127.0.0.1:8000", "http://127.0.0.1:8000"),
])
def test_migrate_only_the_old_packaged_default(tmp_path, monkeypatch, stored, expected):
    monkeypatch.setenv("SENSORLAB_PC_HOME", str(tmp_path))
    monkeypatch.setattr(config, "API_BASE", config.PRODUCTION_API)
    path = tmp_path / "config.json"
    path.write_text(json.dumps({"api_base": stored, "theme": "dark", "project_root": "custom-data"}))
    settings = config.AppConfig.load()
    assert settings.api_base == expected
    assert settings.theme == "dark"
    assert settings.project_root == "custom-data"

    settings.api_base = config.LEGACY_PRODUCTION_API
    settings.save()
    assert config.AppConfig.load().api_base == config.LEGACY_PRODUCTION_API


def test_new_install_can_save_an_explicit_legacy_address(tmp_path, monkeypatch):
    monkeypatch.setenv("SENSORLAB_PC_HOME", str(tmp_path))
    monkeypatch.setattr(config, "API_BASE", config.PRODUCTION_API)
    settings = config.AppConfig.load()
    settings.api_base = config.LEGACY_PRODUCTION_API
    settings.save()
    assert config.AppConfig.load().api_base == config.LEGACY_PRODUCTION_API
