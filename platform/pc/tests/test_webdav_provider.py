"""WebDAV（D 通道）适配器测试：进程内 fake WebDAV 服务。

fake 服务覆盖 PROPFIND（multistatus XML）/ PUT / GET / DELETE / MKCOL / HEAD 与 Basic Auth，
全部在 127.0.0.1 随机端口，不访问真实外网；测试数据放 workdir fixture（不用 tmp_path）。
"""

from __future__ import annotations

import base64
import os
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from pc.app.io.cloud_sync import CloudSync
from pc.app.io.storage import (
    StorageAuthError,
    StorageError,
    StorageNotFoundError,
    StorageProtocolError,
    WebDavProvider,
)
from pc.app.projects import ProjectStore
from pc.app.transfer import import_zip
from pc.tests.support import make_session_zip

USER = "alice"
PASSWORD = "s3cret"
BASE_PATH = "/dav"


class _WebDavState:
    def __init__(self, base_path: str = BASE_PATH, username: str = USER, password: str = PASSWORD):
        self.base_path = base_path.rstrip("/")
        self.username = username
        self.password = password
        self.files: dict[str, bytes] = {}
        self.dirs: set[str] = {""}
        self.requests: list[tuple[str, str]] = []
        self.broken_xml = False

    def ensure_dir(self, remote_path: str) -> None:
        current = ""
        for part in remote_path.split("/"):
            if not part:
                continue
            current = part if not current else current + "/" + part
            self.dirs.add(current)

    def put_file(self, remote_path: str, payload: bytes) -> None:
        parent = remote_path.rsplit("/", 1)[0] if "/" in remote_path else ""
        if parent:
            self.ensure_dir(parent)
        self.files[remote_path] = payload


class _WebDavHandler(BaseHTTPRequestHandler):
    """按 WebDAV 语义实现的最小服务端（内存文件系统）。"""

    protocol_version = "HTTP/1.0"

    def log_message(self, *args) -> None:  # noqa: A002 - 测试内屏蔽访问日志
        return

    @property
    def state(self) -> _WebDavState:
        return self.server.state  # type: ignore[attr-defined]

    # -- 通用辅助 ---------------------------------------------------------
    def _relative(self) -> str | None:
        path = urllib.parse.unquote(urllib.parse.urlsplit(self.path).path)
        base = self.state.base_path
        if base:
            if path == base or path == base + "/":
                return ""
            if path.startswith(base + "/"):
                return path[len(base) + 1:].rstrip("/")
            return None
        return path.strip("/")

    def _authorized(self) -> bool:
        expected = "Basic " + base64.b64encode(
            (self.state.username + ":" + self.state.password).encode("utf-8")
        ).decode("ascii")
        return self.headers.get("Authorization") == expected

    def _send(self, status: int, body: bytes = b"", content_type: str = "", headers: dict | None = None) -> None:
        extra = dict(headers or {})
        if "Content-Length" not in extra:
            extra["Content-Length"] = str(len(body))
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        for key, value in extra.items():
            self.send_header(key, value)
        self.end_headers()
        if body and self.command != "HEAD":
            self.wfile.write(body)

    def _drain_body(self) -> None:
        length = int(self.headers.get("Content-Length") or 0)
        if length > 0:
            self.rfile.read(length)

    def _guard(self, *, drain_body: bool = False) -> str | None:
        self.state.requests.append((self.command, self.path))
        if drain_body:
            # PROPFIND 带 XML body；HTTP/1.0 关闭连接前必须读掉，否则 Windows 侧可能 RST。
            self._drain_body()
        if not self._authorized():
            self._send(401, b"unauthorized", "text/plain")
            return None
        relative = self._relative()
        if relative is None:
            self._send(404, b"not found", "text/plain")
        return relative

    # -- WebDAV 方法 ------------------------------------------------------
    def do_PROPFIND(self) -> None:  # noqa: N802 - http.server 约定
        relative = self._guard(drain_body=True)
        if relative is None:
            return
        if relative not in self.state.dirs:
            return self._send(404, b"not found", "text/plain")
        if self.state.broken_xml:
            return self._send(207, b"<broken", "application/xml")
        entries: list[tuple[str, bool]] = [(relative, True)]
        for directory in sorted(self.state.dirs):
            if directory and directory != relative and os.path.dirname(directory) == relative:
                entries.append((directory, True))
        for file_path in sorted(self.state.files):
            if os.path.dirname(file_path) == relative:
                entries.append((file_path, False))
        xml = ['<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">']
        for path, is_dir in entries:
            href = self.state.base_path + "/" + (urllib.parse.quote(path, safe="/") if path else "")
            if is_dir and not href.endswith("/"):
                href += "/"
            resource_type = (
                "<D:resourcetype><D:collection/></D:resourcetype>"
                if is_dir
                else "<D:resourcetype/>"
            )
            size = (
                ""
                if is_dir
                else "<D:getcontentlength>%d</D:getcontentlength>" % len(self.state.files[path])
            )
            xml.append(
                "<D:response><D:href>%s</D:href><D:propstat><D:prop>%s%s"
                "<D:getlastmodified>Thu, 04 Dec 2026 02:15:00 GMT</D:getlastmodified>"
                "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
                % (href, resource_type, size)
            )
        xml.append("</D:multistatus>")
        self._send(207, "".join(xml).encode("utf-8"), "application/xml; charset=utf-8")

    def do_PUT(self) -> None:  # noqa: N802
        relative = self._guard()
        if relative is None:
            return
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length)
        parent = os.path.dirname(relative)
        if parent and parent not in self.state.dirs:
            return self._send(409, b"conflict", "text/plain")
        if relative in self.state.dirs:
            return self._send(405, b"is a collection", "text/plain")
        existed = relative in self.state.files
        self.state.files[relative] = body
        self._send(204 if existed else 201)

    def do_GET(self) -> None:  # noqa: N802
        relative = self._guard()
        if relative is None:
            return
        if relative in self.state.files:
            return self._send(200, self.state.files[relative], "application/octet-stream")
        return self._send(404, b"not found", "text/plain")

    def do_HEAD(self) -> None:  # noqa: N802
        relative = self._guard()
        if relative is None:
            return
        if relative in self.state.files:
            return self._send(
                200,
                b"",
                headers={"Content-Length": str(len(self.state.files[relative]))},
            )
        if relative in self.state.dirs:
            return self._send(200, b"")
        return self._send(404, b"", "text/plain")

    def do_DELETE(self) -> None:  # noqa: N802
        relative = self._guard()
        if relative is None:
            return
        if relative in self.state.files:
            del self.state.files[relative]
            return self._send(204)
        if relative in self.state.dirs:
            nested = any(
                path.startswith(relative + "/")
                for path in list(self.state.files) + list(self.state.dirs)
                if path
            )
            if nested:
                return self._send(409, b"not empty", "text/plain")
            self.state.dirs.discard(relative)
            return self._send(204)
        return self._send(404, b"not found", "text/plain")

    def do_MKCOL(self) -> None:  # noqa: N802
        relative = self._guard()
        if relative is None:
            return
        if relative in self.state.files or relative in self.state.dirs:
            return self._send(405, b"exists", "text/plain")
        parent = os.path.dirname(relative)
        if parent and parent not in self.state.dirs:
            return self._send(409, b"no parent", "text/plain")
        self.state.dirs.add(relative)
        return self._send(201)


class _FakeWebDavHttpServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class FakeWebDavServer:
    """进程内 fake WebDAV 服务（内存文件系统 + Basic Auth）。"""

    def __init__(
        self,
        base_path: str = BASE_PATH,
        username: str = USER,
        password: str = PASSWORD,
    ):
        self.state = _WebDavState(base_path, username, password)
        self._httpd = _FakeWebDavHttpServer(("127.0.0.1", 0), _WebDavHandler)
        self._httpd.state = self.state  # type: ignore[attr-defined]
        self._thread = threading.Thread(
            target=self._httpd.serve_forever,
            kwargs={"poll_interval": 0.02},
            daemon=True,
        )

    @property
    def port(self) -> int:
        return int(self._httpd.server_address[1])

    def url(self, suffix: str = "") -> str:
        return "http://127.0.0.1:%d%s%s" % (self.port, self.state.base_path, suffix)

    def start(self) -> "FakeWebDavServer":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()
        self._thread.join(timeout=5)


def _provider(server: FakeWebDavServer, *, username: str = USER, password: str = PASSWORD, timeout: float = 5.0) -> WebDavProvider:
    return WebDavProvider(server.url("/"), username, password, timeout=timeout)


def _zip_bytes() -> bytes:
    return b"PK\x03\x04payload-bytes-123456"


# ---------------------------------------------------------------------------
# PROPFIND 列表解析
# ---------------------------------------------------------------------------
def test_webdav_propfind_list_parsing(workdir):
    server = FakeWebDavServer().start()
    try:
        server.state.ensure_dir("data")
        server.state.put_file("data/a.zip", _zip_bytes())
        server.state.put_file("root.txt", b"root")
        provider = _provider(server)

        root_items = {item.remote_path: item for item in provider.list("")}
        assert set(root_items) == {"data", "root.txt"}
        assert root_items["data"].is_dir is True
        assert root_items["root.txt"].is_dir is False
        assert root_items["root.txt"].size == len(b"root")
        assert root_items["root.txt"].modified.startswith("Thu, 04 Dec 2026")
        assert "data/a.zip" not in root_items

        data_items = {item.remote_path: item for item in provider.list("data")}
        assert set(data_items) == {"data/a.zip"}
        assert data_items["data/a.zip"].name == "a.zip"
        assert data_items["data/a.zip"].size == len(_zip_bytes())

        server.state.ensure_dir("data/sub")
        assert provider.list("data") and "data/sub" in {item.remote_path for item in provider.list("data")}
        assert any(method == "PROPFIND" for method, _path in server.state.requests)
    finally:
        server.stop()


# ---------------------------------------------------------------------------
# PUT / GET / HEAD
# ---------------------------------------------------------------------------
def test_webdav_upload_download_roundtrip(workdir):
    server = FakeWebDavServer().start()
    try:
        provider = _provider(server)
        provider.mkdir("data")
        local = workdir / "payload.zip"
        local.write_bytes(_zip_bytes())

        item = provider.upload(local, "data/payload.zip")
        assert item.remote_path == "data/payload.zip"
        assert item.size == local.stat().st_size and item.is_dir is False
        assert server.state.files["data/payload.zip"] == local.read_bytes()
        assert provider.exists("data/payload.zip") is True

        destination = workdir / "roundtrip.zip"
        returned = provider.download("data/payload.zip", destination)
        assert returned == destination
        assert destination.read_bytes() == local.read_bytes()
        methods = [method for method, _path in server.state.requests]
        assert "PUT" in methods and "GET" in methods and "HEAD" in methods
    finally:
        server.stop()


# ---------------------------------------------------------------------------
# MKCOL / DELETE / exists
# ---------------------------------------------------------------------------
def test_webdav_mkdir_delete_and_exists(workdir):
    server = FakeWebDavServer().start()
    try:
        provider = _provider(server)
        created = provider.mkdir("data/sub")
        assert created.is_dir is True and created.remote_path == "data/sub"
        assert "data/sub" in server.state.dirs
        assert provider.mkdir("data/sub").is_dir is True  # 已存在仍返回目录条目
        assert provider.exists("data/sub") is True
        assert provider.exists("") is True
        assert provider.exists("missing.zip") is False

        server.state.put_file("data/a.zip", b"abc")
        assert provider.delete("data/a.zip") is True
        assert "data/a.zip" not in server.state.files
        assert provider.delete("data/a.zip") is False
        with pytest.raises(StorageError, match="409|目录冲突"):
            provider.delete("data")
    finally:
        server.stop()


# ---------------------------------------------------------------------------
# 鉴权 / 404 / 409 / 协议 / 路径安全 / 连接失败
# ---------------------------------------------------------------------------
def test_webdav_auth_and_not_found_errors(workdir):
    server = FakeWebDavServer().start()
    try:
        local = workdir / "payload.zip"
        local.write_bytes(_zip_bytes())
        bad = _provider(server, password="wrong")
        with pytest.raises(StorageAuthError, match="认证|401"):
            bad.list("")
        with pytest.raises(StorageAuthError, match="认证|401"):
            bad.upload(local, "x.zip")

        anonymous = _provider(server, username="", password="")
        with pytest.raises(StorageAuthError):
            anonymous.list("")

        provider = _provider(server)
        with pytest.raises(StorageNotFoundError, match="404"):
            provider.list("missing")
        with pytest.raises(StorageNotFoundError, match="404"):
            provider.download("missing.zip", workdir / "x.zip")
        assert not (workdir / "x.zip").exists()
        with pytest.raises(StorageError, match="409|目录冲突"):
            provider.upload(local, "no-parent/payload.zip")
    finally:
        server.stop()


def test_webdav_protocol_path_and_scheme_errors(workdir):
    server = FakeWebDavServer().start()
    try:
        provider = _provider(server)
        server.state.broken_xml = True
        with pytest.raises(StorageProtocolError, match="XML|multistatus"):
            provider.list("")
        server.state.broken_xml = False

        local = workdir / "payload.zip"
        local.write_bytes(_zip_bytes())
        before = len(server.state.requests)
        for bad_path in ("../evil.zip", "/abs.zip", "a/../b.zip", r"a\b.zip"):
            with pytest.raises(StorageError):
                provider.upload(local, bad_path)
            with pytest.raises(StorageError):
                provider.download(bad_path, workdir / "bad.zip")
        assert len(server.state.requests) == before
        assert not (workdir / "bad.zip").exists()

        with pytest.raises(StorageError, match="http://"):
            WebDavProvider("ftp://dav.example.com/remote.php/dav")
        with pytest.raises(StorageError, match="不能为空"):
            WebDavProvider("")
    finally:
        server.stop()


def test_webdav_connection_error_is_readable(workdir):
    server = FakeWebDavServer().start()
    url = server.url("/")
    server.stop()
    provider = WebDavProvider(url, USER, PASSWORD, timeout=1.5)
    with pytest.raises(StorageError, match="连接|超时"):
        provider.list("")


# ---------------------------------------------------------------------------
# CloudSync 集成：ProjectStore 数据集 -> WebDAV -> 另一 ProjectStore
# ---------------------------------------------------------------------------
def test_cloud_sync_roundtrip_over_webdav(workdir):
    server = FakeWebDavServer().start()
    try:
        provider = _provider(server)
        store_a = ProjectStore(workdir / "project_a")
        record = import_zip(store_a, make_session_zip(workdir / "session.zip"))
        sync_a = CloudSync(store_a, provider, remote_prefix="sensorlab")
        upload = sync_a.upload_dataset(record.dataset_id)
        assert upload.status == "ok"
        assert upload.remote_path == "sensorlab/S_TEST_001.zip"
        assert provider.exists(upload.remote_path)
        assert server.state.files[upload.remote_path]

        store_b = ProjectStore(workdir / "project_b")
        sync_b = CloudSync(store_b, provider, remote_prefix="sensorlab")
        imported = sync_b.download_dataset(upload.remote_path)
        assert imported.dataset_id == record.dataset_id
        assert [item.dataset_id for item in store_b.list()] == [record.dataset_id]
        assert sync_b.sync_records()[-1].direction == "download"
        assert [path.name for path in store_b.root.iterdir() if path.name.startswith("_cloud_")] == []
    finally:
        server.stop()
