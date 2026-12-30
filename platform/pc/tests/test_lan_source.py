"""局域网传输（B 通道）PC 客户端测试：进程内 fake HTTP 服务。

用 http.server.ThreadingHTTPServer 在本机随机端口模拟 Android LanTransferService，
覆盖协议 shared/LAN_PROTOCOL.md 的正常路径与错误路径；不使用 tmp_path（沙箱 TEMP 不可写），
全部落在 workdir fixture 内。
"""

from __future__ import annotations

import json
import socket
import threading
import time
import urllib.parse
import zipfile
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from pc.app.io.lan_source import (
    LAN_SCHEMA,
    LanAuthError,
    LanClient,
    LanDataset,
    LanError,
    LanNotFoundError,
    LanProtocolError,
    LanSource,
    validate_dataset_id,
)
from pc.app.io.sources import DatasetSource, SourceItem
from pc.app.projects import ProjectStore
from pc.tests.support import make_session_zip

SESSION_ID = "S_LAN_001"
CALIB_ID = "DS_LAN_001"
TOKEN = "654321"


class _FakeHandler(BaseHTTPRequestHandler):
    """按 LAN_PROTOCOL.md 实现的最小 fake 服务。"""

    def log_message(self, *args) -> None:  # noqa: A002 - 测试内屏蔽访问日志
        return

    def _write(self, status: int, payload, content_type: str = "application/json") -> None:
        if isinstance(payload, bytes):
            body = payload
        else:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _authorized(self) -> bool:
        return self.headers.get("X-SensorLab-Token") == self.server.token

    def do_GET(self) -> None:  # noqa: N802 - http.server 约定
        path = urllib.parse.unquote(urllib.parse.urlsplit(self.path).path)
        self.server.requests.append(path)
        if path == "/api/info":
            self._write(
                200,
                {
                    "schema": self.server.schema,
                    "device": "FakePhone X",
                    "app_version": "1.3.0-online",
                    "port": self.server.server_address[1],
                    "platform": "android",
                },
            )
            return
        if not self._authorized():
            self._write(401, {"error": "unauthorized"})
            return
        if path == "/api/datasets":
            self._write(200, {"schema": self.server.schema, "datasets": self.server.datasets})
            return
        prefix = "/api/datasets/"
        if path.startswith(prefix) and path.endswith(".zip"):
            dataset_id = path[len(prefix):-4]
            payload = self.server.zips.get(dataset_id)
            if payload is None:
                self._write(404, {"error": "dataset_not_found"})
                return
            self._write(200, payload, content_type="application/zip")
            return
        self._write(404, {"error": "not_found"})


class _FakeLanHttpServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address, *, token, schema, datasets, zips):
        self.token = token
        self.schema = schema
        self.datasets = datasets
        self.zips = zips
        self.requests: list[str] = []
        super().__init__(address, _FakeHandler)


class FakeLanServer:
    """进程内 fake 手机局域网服务（随机端口，127.0.0.1）。"""

    def __init__(self, *, token=TOKEN, schema=LAN_SCHEMA, datasets=None, zips=None):
        self._httpd = _FakeLanHttpServer(
            ("127.0.0.1", 0),
            token=token,
            schema=schema,
            datasets=list(datasets or []),
            zips=dict(zips or {}),
        )
        self._thread = threading.Thread(
            target=self._httpd.serve_forever,
            kwargs={"poll_interval": 0.02},
            daemon=True,
        )

    @property
    def host(self) -> str:
        return "127.0.0.1"

    @property
    def port(self) -> int:
        return int(self._httpd.server_address[1])

    @property
    def requests(self) -> list[str]:
        return self._httpd.requests

    def start(self) -> "FakeLanServer":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()
        self._thread.join(timeout=5)


@contextmanager
def fake_lan(workdir, *, token=TOKEN, schema=LAN_SCHEMA):
    """启动 fake 服务：S_LAN_001 可下载（真实会话 ZIP），DS_LAN_001 仅列表可见。"""
    server_zip = make_session_zip(workdir / "server" / (SESSION_ID + ".zip"), SESSION_ID)
    payload = server_zip.read_bytes()
    datasets = [
        {"id": SESSION_ID, "kind": "session", "bytes": len(payload), "files": 3, "modified": "2026-12-04T02:15:00Z"},
        {"id": CALIB_ID, "kind": "calibration", "bytes": 123456789, "files": 210, "modified": "2020-01-01T12:00:01Z"},
    ]
    server = FakeLanServer(token=token, schema=schema, datasets=datasets, zips={SESSION_ID: payload}).start()
    try:
        yield server
    finally:
        server.stop()


def _client(server: FakeLanServer, token: str = TOKEN, **kwargs) -> LanClient:
    return LanClient(server.host, server.port, token=token, timeout=5, **kwargs)


# ---------------------------------------------------------------------------
# 正常路径
# ---------------------------------------------------------------------------
def test_lan_client_info_and_datasets(workdir):
    with fake_lan(workdir) as server:
        client = _client(server)
        info = client.info()
        assert info["schema"] == LAN_SCHEMA
        assert info["device"] == "FakePhone X"
        assert info["port"] == server.port

        datasets = client.datasets()
        assert [item.dataset_id for item in datasets] == [SESSION_ID, CALIB_ID]
        assert datasets[0].kind == "session"
        assert datasets[0].bytes > 0
        assert datasets[0].files == 3
        assert datasets[0].modified == "2026-12-04T02:15:00Z"
        assert datasets[1].kind == "calibration"
        assert SESSION_ID in datasets[0].label
        assert "/api/info" in server.requests
        assert "/api/datasets" in server.requests


def test_lan_client_downloads_zip_and_maps_404(workdir):
    with fake_lan(workdir) as server:
        client = _client(server)
        expected = (workdir / "server" / (SESSION_ID + ".zip")).read_bytes()
        dest = workdir / "downloads" / (SESSION_ID + ".zip")
        reported: list[tuple[int, int | None]] = []
        client.download_dataset(SESSION_ID, dest, progress=lambda done, total: reported.append((done, total)))
        assert dest.exists()
        assert dest.read_bytes() == expected
        with zipfile.ZipFile(dest) as archive:
            assert any(name.endswith("session_manifest.json") for name in archive.namelist())
        assert reported
        assert reported[-1][0] == len(expected) and reported[-1][1] == len(expected)
        assert "/api/datasets/%s.zip" % SESSION_ID in server.requests

        missing = workdir / "downloads" / "S_MISSING.zip"
        with pytest.raises(LanNotFoundError, match="不存在"):
            client.download_dataset("S_MISSING", missing)
        assert not missing.exists()


def test_lan_client_download_size_limit(workdir):
    with fake_lan(workdir) as server:
        client = _client(server, max_download_bytes=32)
        dest = workdir / "limited.zip"
        with pytest.raises(LanError, match="过大"):
            client.download_dataset(SESSION_ID, dest)
        assert not dest.exists()


# ---------------------------------------------------------------------------
# 鉴权 / 协议 / 非法 id
# ---------------------------------------------------------------------------
def test_lan_client_rejects_wrong_token(workdir):
    with fake_lan(workdir) as server:
        client = _client(server, token="000000")
        with pytest.raises(LanAuthError, match="访问码|401"):
            client.datasets()
        # /api/info 不需要鉴权
        assert client.info()["schema"] == LAN_SCHEMA

        missing_token = LanClient(server.host, server.port, token="", timeout=5)
        with pytest.raises(LanAuthError, match="访问码"):
            missing_token.datasets()


def test_lan_protocol_schema_mismatch_rejected(workdir):
    with fake_lan(workdir, schema="sensorlab.lan/v2") as server:
        client = _client(server)
        with pytest.raises(LanProtocolError, match="协议"):
            client.info()
        with pytest.raises(LanProtocolError, match="协议"):
            client.datasets()


def test_lan_dataset_id_whitelist(workdir):
    with fake_lan(workdir) as server:
        client = _client(server)
        before = len(server.requests)
        for bad in ("../evil", "a/b", r"a\b", "..", "", "S 001", "S/../../x", ".hidden"):
            with pytest.raises(LanError):
                validate_dataset_id(bad)
            with pytest.raises(LanError):
                client.download_dataset(bad, workdir / "bad.zip")
        assert len(server.requests) == before
        assert not (workdir / "bad.zip").exists()
        assert validate_dataset_id(" " + SESSION_ID + " ") == SESSION_ID


# ---------------------------------------------------------------------------
# LanSource：下载 -> import_zip -> 回执
# ---------------------------------------------------------------------------
def test_lan_source_fetch_import_and_receipt(workdir):
    store = ProjectStore(workdir / "project")
    progress: list[str] = []
    with fake_lan(workdir) as server:
        source = LanSource(store, _client(server))
        assert isinstance(source, DatasetSource)

        items = source.list()
        assert [item.item_id for item in items] == [SESSION_ID, CALIB_ID]
        item = items[0]
        assert isinstance(item, SourceItem)
        assert item.source_id == "lan"
        assert isinstance(item.payload, LanDataset)

        record = source.fetch(item, progress=progress.append)
        assert record.dataset_id == SESSION_ID
        assert record.kind == "session"
        assert (workdir / "project").exists()
        assert "/api/datasets/%s.zip" % SESSION_ID in server.requests

        receipt = source.receipt(record)
        assert receipt["schema"] == "sensorlab.import_receipt/v1"
        assert receipt["dataset_id"] == SESSION_ID
        assert receipt["source"].startswith("zip:")
        assert any(entry["path"].endswith("imu/accel.csv") for entry in receipt["files"])
        assert [dataset.dataset_id for dataset in store.list()] == [SESSION_ID]
        assert any("下载" in text for text in progress)
        assert progress[-1].startswith("局域网导入完成")
        assert [path.name for path in store.root.iterdir() if path.name.startswith("_staging_lan_")] == []
        assert not (store.root / "_lan_cache").exists()


def test_lan_source_missing_dataset_404_and_empty_selection(workdir):
    store = ProjectStore(workdir / "project")
    with fake_lan(workdir) as server:
        source = LanSource(store, _client(server))
        with pytest.raises(LanError, match="选择"):
            source.fetch(None)
        item = SourceItem(
            source_id="lan",
            item_id="S_MISSING",
            label="会话 · S_MISSING",
            payload=LanDataset(dataset_id="S_MISSING", kind="session", bytes=100, files=1),
        )
        with pytest.raises(LanNotFoundError, match="不存在"):
            source.fetch(item)
        assert store.list() == []
        assert [path.name for path in store.root.iterdir() if path.name.startswith("_staging_lan_")] == []


def test_lan_source_reimport_raises_file_exists(workdir):
    store = ProjectStore(workdir / "project")
    with fake_lan(workdir) as server:
        source = LanSource(store, _client(server))
        item = source.list()[0]
        source.fetch(item)
        with pytest.raises(FileExistsError):
            source.fetch(item)
        assert [path.name for path in store.root.iterdir() if path.name.startswith("_staging_lan_")] == []


def test_lan_source_keep_zip_optional(workdir):
    store = ProjectStore(workdir / "project")
    with fake_lan(workdir) as server:
        source = LanSource(store, _client(server), keep_zip=True)
        record = source.fetch(source.list()[0])
        cached = store.root / "_lan_cache" / ("lan_" + record.dataset_id + ".zip")
        assert cached.exists()
        assert [path.name for path in (store.root / "_lan_cache").iterdir()] == [cached.name]
        assert [path.name for path in store.root.iterdir() if path.name.startswith("_staging_lan_")] == []


# ---------------------------------------------------------------------------
# 连接失败 / 超时
# ---------------------------------------------------------------------------
class _SilentTcpServer:
    """只接受连接但不应答的 TCP 服务，用于稳定触发客户端读超时。"""

    def __init__(self):
        self._sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._sock.bind(("127.0.0.1", 0))
        self._sock.listen(5)
        self._sock.settimeout(0.2)
        self.port = int(self._sock.getsockname()[1])
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._serve, daemon=True)

    def _serve(self) -> None:
        while not self._stop.is_set():
            try:
                conn, _ = self._sock.accept()
            except (socket.timeout, OSError):
                continue
            threading.Thread(target=self._hold, args=(conn,), daemon=True).start()

    @staticmethod
    def _hold(conn) -> None:
        try:
            conn.settimeout(2.0)
            try:
                conn.recv(1024)
            except OSError:
                pass
            time.sleep(1.2)
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def start(self) -> "_SilentTcpServer":
        self._thread.start()
        return self

    def close(self) -> None:
        self._stop.set()
        try:
            self._sock.close()
        except OSError:
            pass


def test_lan_client_timeout_is_readable(workdir):
    server = _SilentTcpServer().start()
    try:
        client = LanClient("127.0.0.1", server.port, token=TOKEN, timeout=0.4)
        started = time.monotonic()
        with pytest.raises(LanError, match="超时"):
            client.info()
        assert time.monotonic() - started < 5
    finally:
        server.close()
def test_lan_client_connection_refused_is_readable(workdir):
    with fake_lan(workdir) as server:
        host, port = server.host, server.port
    client = LanClient(host, port, token=TOKEN, timeout=2)
    with pytest.raises(LanError, match="连接"):
        client.info()
