"""Create and verify the manifest for a Windows release."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

from pc.app.windows_updates import Release, installer_name


def build_manifest(installer: Path, version: str) -> Release:
    if installer.name != installer_name(version):
        raise ValueError("安装包文件名与版本不一致")
    with installer.open("rb") as source:
        checksum = hashlib.file_digest(source, "sha256").hexdigest()
    return Release.parse(Release(version, checksum, installer.stat().st_size).manifest())


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version")
    parser.add_argument("installer", type=Path)
    args = parser.parse_args()
    release = build_manifest(args.installer, args.version)
    args.installer.with_name("online.json").write_text(json.dumps(release.manifest(), indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
