"""Release metadata bundled with the Windows build."""

import json
from pathlib import Path
import re
from urllib.parse import urlsplit


def version_tuple(version: str) -> tuple[int, int, int]:
    if not isinstance(version, str) or not re.fullmatch(r"(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){2}", version):
        raise ValueError("版本号必须为三段数字，例如 0.2.0")
    major, minor, patch = map(int, version.split("."))
    if max(major, minor, patch) > 65535:
        raise ValueError("版本号超过 Windows 支持的范围")
    return major, minor, patch


def https_base(url: str) -> str:
    address = urlsplit(url)
    if (
        address.scheme != "https" or not address.hostname or address.username is not None
        or address.password is not None or "?" in url or "#" in url
        or "\\" in url or any(ord(char) <= 32 or ord(char) == 127 for char in url)
    ):
        raise ValueError("必须使用有效的 HTTPS 地址")
    return url.rstrip("/")


_metadata_file = Path(__file__).with_name("build-info.json")
if _metadata_file.is_file():
    _metadata = json.loads(_metadata_file.read_text(encoding="utf-8"))
    VERSION = _metadata["version"]
    version_tuple(VERSION)
    API_BASE = https_base(_metadata["api_base"])
    UPDATE_BASE = https_base(_metadata["update_base"])
else:
    VERSION = "0.1.0"
    API_BASE = "http://127.0.0.1:8000"
    UPDATE_BASE = ""
