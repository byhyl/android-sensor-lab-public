"""Download Windows releases from the HTTPS origin baked into the client."""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import tempfile
from dataclasses import dataclass
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, build_opener

from .build_info import VERSION, https_base, version_tuple

MAX_MANIFEST = 16 * 1024
MAX_INSTALLER = 500 * 1024 * 1024


class UpdateError(ValueError):
    pass


def installer_name(version: str) -> str:
    version_tuple(version)
    return f"SensorLabPC-{version}-win-x64.exe"


@dataclass(frozen=True)
class Release:
    version: str
    sha256: str
    size: int

    @classmethod
    def parse(cls, data: dict) -> Release:
        if not isinstance(data, dict) or data.get("channel") != "stable" or data.get("platform") != "windows-x64":
            raise UpdateError("更新清单的通道或平台不匹配")
        version, sha, size = (data.get(key) for key in ("version", "sha256", "size"))
        version_tuple(version)
        if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-f]{64}", sha):
            raise UpdateError("更新清单的 SHA-256 不正确")
        if type(size) is not int or not 0 < size <= MAX_INSTALLER:
            raise UpdateError("安装包大小超出限制")
        return cls(version, sha, size)

    def manifest(self) -> dict:
        return {"channel": "stable", "platform": "windows-x64",
                "version": self.version, "sha256": self.sha256, "size": self.size}


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise UpdateError("更新服务返回了重定向")


class UpdateClient:
    def __init__(self, base: str):
        self.base = https_base(base)
        self.opener = build_opener(NoRedirects())

    def check(self, installed: str = VERSION) -> Release | None:
        try:
            with self.opener.open(f"{self.base}/online.json", timeout=15) as response:
                raw = response.read(MAX_MANIFEST + 1)
        except HTTPError as error:
            if error.code == 404:
                return None
            raise
        if len(raw) > MAX_MANIFEST:
            raise UpdateError("更新清单过大")
        release = Release.parse(json.loads(raw))
        return release if version_tuple(release.version) > version_tuple(installed) else None

    def download(self, release: Release, progress=lambda percent: None) -> Path:
        folder = Path(tempfile.mkdtemp(prefix="sensorlab-pc-update-"))
        destination = folder / installer_name(release.version)
        checksum = hashlib.sha256()
        total = 0
        try:
            with self.opener.open(f"{self.base}/{destination.name}", timeout=20) as response, destination.open("xb") as output:
                while chunk := response.read(256 * 1024):
                    total += len(chunk)
                    if total > release.size:
                        raise UpdateError("安装包实际大小超过清单记录")
                    checksum.update(chunk)
                    output.write(chunk)
                    progress(total * 100 // release.size)
            if total != release.size or checksum.hexdigest() != release.sha256:
                raise UpdateError("安装包校验失败，请重新下载")
            return destination
        except Exception:
            shutil.rmtree(folder, ignore_errors=True)
            raise
