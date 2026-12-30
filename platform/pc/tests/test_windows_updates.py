import hashlib
import io
import json
import subprocess
import sys

import pytest

from pc.app.build_info import version_tuple
from pc.app.windows_updates import NoRedirects, Release, UpdateClient, UpdateError, installer_name
from pc.release.publish import REMOTE


def release_for(data=b"MZinstaller", version="0.2.0"):
    return Release(version, hashlib.sha256(data).hexdigest(), len(data))


def test_update_check_validates_platform_and_version(monkeypatch):
    client = UpdateClient("https://updates.example.test/updates/windows")
    release = release_for()
    payload = release.manifest()
    monkeypatch.setattr(client.opener, "open", lambda *_args, **_kwargs: io.BytesIO(json.dumps(payload).encode()))
    assert client.check("0.1.0") == release
    assert client.check("0.2.0") is None
    assert client.check("0.3.0") is None
    payload["platform"] = "android"
    with pytest.raises(UpdateError):
        client.check("0.1.0")
    with pytest.raises(ValueError):
        version_tuple("0.2.0-preview")
    with pytest.raises(ValueError):
        UpdateClient("http://updates.example.test")


def test_download_verifies_hash_and_uses_only_release_origin(tmp_path, monkeypatch):
    client = UpdateClient("https://updates.example.test/updates/windows")
    content = b"MZinstaller"
    release = release_for(content)
    urls = []

    def open_file(url, **kwargs):
        urls.append(url)
        return io.BytesIO(content)

    monkeypatch.setattr(client.opener, "open", open_file)
    monkeypatch.setattr("tempfile.tempdir", str(tmp_path))
    progress = []
    assert client.download(release, progress.append).read_bytes() == content
    assert urls == ["https://updates.example.test/updates/windows/SensorLabPC-0.2.0-win-x64.exe"]
    assert progress[-1] == 100
    folders = list(tmp_path.iterdir())
    with pytest.raises(UpdateError, match="校验失败"):
        client.download(release_for(b"x" * len(content)))
    assert list(tmp_path.iterdir()) == folders
    with pytest.raises(UpdateError, match="重定向"):
        NoRedirects().redirect_request(None, None, 302, "", {}, "https://example.test/")


@pytest.mark.skipif(sys.platform == "win32", reason="The remote publisher runs on Linux")
def test_publish_installs_before_switching_and_refuses_a_downgrade(tmp_path):
    content = b"MZinstaller"

    def remote(action, *args, data=None, check=True):
        return subprocess.run(
            [sys.executable, "-c", REMOTE, action, str(tmp_path), *args],
            input=data, capture_output=True, check=check,
        )

    def stage_release(release):
        stage = remote("stage").stdout.decode().strip()
        manifest = json.dumps(release.manifest()).encode()
        remote("receive", stage, "online.json", str(len(manifest)), data=manifest)
        remote("receive", stage, "installer.exe", str(len(content)), data=content)
        return stage

    release = release_for(content)
    stage = stage_release(release)
    remote("install", stage)
    assert (tmp_path / installer_name(release.version)).read_bytes() == content
    assert not (tmp_path / "online.json").exists()
    remote("commit", stage)
    assert Release.parse(json.loads((tmp_path / "online.json").read_bytes())) == release
    remote("clean", stage)
    retry = stage_release(release)
    remote("install", retry)
    remote("commit", retry)
    collision = stage_release(release_for(b"Y" * len(content)))
    refused = remote("install", collision, check=False)
    assert refused.returncode != 0 and b"Refusing" in refused.stderr
    assert (tmp_path / installer_name(release.version)).read_bytes() == content
    earlier = stage_release(release_for(content, "0.1.9"))
    rejected = remote("install", earlier, check=False)
    assert rejected.returncode != 0 and b"Refusing" in rejected.stderr
    assert not (tmp_path / installer_name("0.1.9")).exists()
