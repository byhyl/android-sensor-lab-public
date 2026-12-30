"""Upload a Windows release, then atomically publish its manifest after HTTPS verification."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess

from pc.app.windows_updates import Release, UpdateClient, installer_name
from pc.release.manifest import build_manifest


REMOTE = """
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile

action, root, *args = sys.argv[1:]
root = Path(root).resolve(strict=True)

def version(value):
    if not re.fullmatch(r"(0|[1-9][0-9]{0,4})(\\.(0|[1-9][0-9]{0,4})){2}", value):
        raise ValueError("Invalid version")
    return tuple(map(int, value.split(".")))

def checksum(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

if action == "stage":
    print(Path(tempfile.mkdtemp(prefix=".pc-publish-", dir=root)).name)
    sys.exit(0)

stage_name, *values = args
if not re.fullmatch(r"\\.pc-publish-[a-z0-9_]+", stage_name):
    raise ValueError("Invalid stage")
stage = root / stage_name
if action == "clean":
    shutil.rmtree(stage)
elif action == "receive":
    name, limit = values
    if name not in {"installer.exe", "online.json"}:
        raise ValueError("Invalid staging filename")
    limit = int(limit)
    with (stage / name).open("xb") as out:
        written = 0
        while chunk := sys.stdin.buffer.read(256 * 1024):
            written += len(chunk)
            if written > limit:
                raise ValueError("Upload exceeds expected size")
            out.write(chunk)
        if written != limit:
            raise ValueError("Incomplete upload")
else:
    manifest = stage / "online.json"
    payload = json.loads(manifest.read_bytes())
    candidate = version(payload["version"])
    live_manifest = root / "online.json"
    installer = root / ("SensorLabPC-" + payload["version"] + "-win-x64.exe")
    with (root / ".publish.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if live_manifest.exists():
            current = json.loads(live_manifest.read_bytes())
            if candidate < version(current["version"]) or (
                candidate == version(current["version"]) and current != payload
            ):
                raise ValueError("Refusing to replace a current or newer release")
        if action == "install":
            staged = stage / "installer.exe"
            if staged.stat().st_size != payload["size"] or checksum(staged) != payload["sha256"]:
                raise ValueError("Staged installer does not match manifest")
            staged.chmod(0o644)
            try:
                os.link(staged, installer)
            except FileExistsError:
                pass
        if installer.stat().st_size != payload["size"] or checksum(installer) != payload["sha256"]:
            raise ValueError("Published installer does not match manifest")
        if action == "commit":
            manifest.chmod(0o644)
            os.replace(manifest, live_manifest)
"""


def publish(directory: Path, base: str, target: str, port: int, remote_dir: str,
            known_hosts: Path, identity: Path) -> None:
    if not re.fullmatch(r"[A-Za-z0-9_.-]+@[A-Za-z0-9][A-Za-z0-9.-]*", target) or target.startswith("-"):
        raise ValueError("SSH target must be user@hostname or user@IPv4")
    if not 1 <= port <= 65535 or not re.fullmatch(r"/[A-Za-z0-9/_-]+", remote_dir):
        raise ValueError("Invalid SSH port or destination directory")
    manifest = directory / "online.json"
    release = Release.parse(json.loads(manifest.read_bytes()))
    if release.version == "0.0.0":
        raise ValueError("A published release must be newer than 0.0.0")
    installer = directory / installer_name(release.version)
    if build_manifest(installer, release.version) != release:
        raise ValueError("Local installer does not match manifest")
    client = UpdateClient(base)

    args = [
        "ssh", "-F", "/dev/null", "-T", "-p", str(port), "-i", str(identity),
        "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes", "-o", "ConnectTimeout=10",
        "-o", "StrictHostKeyChecking=yes", "-o", f"UserKnownHostsFile={known_hosts}", target,
    ]

    def remote(action, *values, source=None):
        command = shlex.join(["python3", "-c", REMOTE, action, remote_dir, *values])
        if source is not None:
            with source.open("rb") as stream:
                subprocess.run([*args, command], stdin=stream, check=True)
            return None
        return subprocess.check_output([*args, command], stdin=subprocess.DEVNULL, text=True).strip()

    stage = remote("stage")
    try:
        remote("receive", stage, "online.json", str(manifest.stat().st_size), source=manifest)
        remote("receive", stage, "installer.exe", str(release.size), source=installer)
        remote("install", stage)
        retrieved = client.download(release)
        shutil.rmtree(retrieved.parent)
        remote("commit", stage)
        if client.check(installed="0.0.0") != release:
            raise ValueError("Manifest was copied but could not be verified through HTTPS")
        print(f"Published Windows {release.version} at {client.base}/online.json")
    finally:
        try:
            remote("clean", stage)
        except subprocess.CalledProcessError:
            print(f"Could not remove staging directory {stage}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    publish(args.directory, os.environ["PC_UPDATE_BASE"], os.environ["PC_SSH_TARGET"],
            int(os.getenv("PC_SSH_PORT", "22")), os.getenv("PC_REMOTE_DIR", "/var/www/sensorlab/updates/windows"),
            Path(os.environ["PC_SSH_KNOWN_HOSTS_FILE"]), Path(os.environ["PC_SSH_IDENTITY_FILE"]))


if __name__ == "__main__":
    main()
