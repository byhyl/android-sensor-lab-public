"""局域网传输（B 通道）PC 客户端与数据源适配器。

协议：shared/LAN_PROTOCOL.md（schema = sensorlab.lan/v1）。

* LanClient：基于标准库 urllib 的 Android 本地 HTTP 服务客户端；
  info() 校验协议版本，datasets() 列出数据集，download_dataset() 流式下载 ZIP；
* LanSource：实现 pc/app/io/sources.py 的 DatasetSource，下载到项目 staging 目录后
  复用 transfer.import_zip 入库并写 import_receipt，成功后清理临时 ZIP。

安全约束：只允许白名单数据集 id（字母/数字/._-，不含路径分隔符与 ..）；
不使用第三方依赖，不引入 TLS（MVP 明文 HTTP）。
"""

from __future__ import annotations

import http.client
import json
import re
import shutil
import socket
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

from ..projects import DatasetRecord, ProjectStore
from ..transfer import import_zip
from .sources import DatasetSource, ProgressCallback, SourceItem, read_receipt

__all__ = [
    "DEFAULT_PORT",
    "LAN_SCHEMA",
    "LanAuthError",
    "LanClient",
    "LanConnectionError",
    "LanDataset",
    "LanError",
    "LanNotFoundError",
    "LanProtocolError",
    "LanSource",
    "LanTimeoutError",
    "validate_dataset_id",
]

# 协议常量（shared/LAN_PROTOCOL.md 第 7 节：不兼容变更升 v2，PC 侧拒绝未知版本）。
LAN_SCHEMA = "sensorlab.lan/v1"
DEFAULT_PORT = 8787
TOKEN_HEADER = "X-SensorLab-Token"
INFO_PATH = "/api/info"
DATASETS_PATH = "/api/datasets"
DOWNLOAD_PATH = "/api/datasets/%s.zip"
CHUNK_SIZE = 64 * 1024
MAX_ID_LENGTH = 128
PROGRESS_STEP = 512 * 1024
USER_AGENT = "SensorLabPC/0.1 (+lan)"

# id 白名单：App 目录名，只允许字母/数字/._-，首字符不允许分隔符或点。
_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
# 下载响应允许的 Content-Type（部分实现给 octet-stream 或不带该头）。
_ZIP_CONTENT_TYPES = {
    "",
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream",
    "binary/octet-stream",
}

DownloadProgress = Callable[[int, "int | None"], None]


# ---------------------------------------------------------------------------
# 错误类型：消息均为可直接展示的中文
# ---------------------------------------------------------------------------
class LanError(RuntimeError):
    """局域网传输错误（连接失败/超时/鉴权/404/协议错误/非法 id 等）。"""


class LanConnectionError(LanError):
    """无法建立 TCP/HTTP 连接（手机服务未开启、IP/端口错误、网络不通）。"""


class LanTimeoutError(LanConnectionError):
    """请求/下载超时。"""


class LanAuthError(LanError):
    """访问码缺失或在手机端校验失败（HTTP 401）。"""


class LanNotFoundError(LanError):
    """请求的数据集不存在（HTTP 404）。"""


class LanProtocolError(LanError):
    """响应不是协议约定格式：schema 不匹配、JSON 非法、ZIP 响应异常等。"""


def validate_dataset_id(dataset_id: Any) -> str:
    """校验远程数据集 id 是否为白名单目录名，返回规范化文本。

    拒绝空值、超长、包含 / \\ 或 .. 的 id，防止路径穿越/任意文件下载。
    """
    text = str(dataset_id or "").strip()
    if not text:
        raise LanError("非法数据集 id：不能为空")
    if len(text) > MAX_ID_LENGTH:
        raise LanError("非法数据集 id：长度超过 %d：" % MAX_ID_LENGTH + text[:32] + "...")
    if "/" in text or "\\" in text or ".." in text or not _ID_RE.fullmatch(text):
        raise LanError("非法数据集 id（只允许字母、数字和 ._-，不能包含路径）：" + text)
    return text


@dataclass(frozen=True)
class LanDataset:
    """远程数据集条目（对应 GET /api/datasets 的 datasets[]）。"""

    dataset_id: str
    kind: str = "session"
    bytes: int = 0
    files: int = 0
    modified: str = ""

    @property
    def id(self) -> str:
        """协议字段名 id 的别名（内部统一用 dataset_id）。"""
        return self.dataset_id

    @property
    def label(self) -> str:
        kind = "标定" if self.kind == "calibration" else "会话"
        parts = [kind, self.dataset_id]
        if self.bytes > 0:
            parts.append("%.1f MB" % (self.bytes / 1e6))
        if self.files > 0:
            parts.append("%d 个文件" % self.files)
        return " · ".join(parts)


def _as_int(value: Any) -> int:
    try:
        number = int(value)
    except (TypeError, ValueError):
        try:
            number = int(float(value))
        except (TypeError, ValueError):
            return 0
    return max(number, 0)


class LanClient:
    """Android 局域网传输服务的最小 HTTP 客户端（urllib，无第三方依赖）。"""

    def __init__(
        self,
        host: str,
        port: int = DEFAULT_PORT,
        token: str = "",
        timeout: float = 10.0,
        max_download_bytes: int | None = None,
    ):
        raw_host = str(host or "").strip()
        raw_port: Any = port
        # 容忍用户直接粘贴 http://ip:port 形式。
        if "://" in raw_host:
            parsed = urllib.parse.urlsplit(raw_host)
            raw_host = parsed.hostname or ""
            if parsed.port:
                raw_port = parsed.port
        raw_host = raw_host.strip().strip("/")
        if not raw_host:
            raise LanError("请输入手机 IP 地址（例如 192.168.1.23）")
        try:
            port_value = int(raw_port)
        except (TypeError, ValueError):
            raise LanError("端口必须是 1-65535 的整数：" + repr(raw_port)) from None
        if not 1 <= port_value <= 65535:
            raise LanError("端口超出范围（1-65535）：%d" % port_value)
        self.host = raw_host
        self.port = port_value
        self.token = str(token or "").strip()
        self.timeout = float(timeout)
        self.max_download_bytes = int(max_download_bytes) if max_download_bytes else None
        if self.max_download_bytes is not None and self.max_download_bytes <= 0:
            self.max_download_bytes = None

    # -- 基础信息 ---------------------------------------------------------
    @property
    def base_url(self) -> str:
        host = "[%s]" % self.host if ":" in self.host and not self.host.startswith("[") else self.host
        return "http://%s:%d" % (host, self.port)

    def __repr__(self) -> str:
        return "LanClient(%r, port=%d)" % (self.host, self.port)

    # -- 公共 API ---------------------------------------------------------
    def info(self) -> dict[str, Any]:
        """GET /api/info：读取设备信息并校验 schema == sensorlab.lan/v1。"""
        data = self._request_json(INFO_PATH, auth=False)
        self._expect_schema(data, "读取设备信息")
        return data

    def datasets(self) -> list[LanDataset]:
        """GET /api/datasets：携带访问码，返回远程数据集列表。"""
        data = self._request_json(DATASETS_PATH, auth=True)
        self._expect_schema(data, "读取数据集列表")
        entries = data.get("datasets")
        if not isinstance(entries, list):
            raise LanProtocolError("手机服务响应缺少 datasets 数组（GET /api/datasets）")
        datasets: list[LanDataset] = []
        seen: set[str] = set()
        for entry in entries:
            if not isinstance(entry, dict):
                raise LanProtocolError("手机服务返回的数据集条目不是 JSON 对象")
            try:
                dataset_id = validate_dataset_id(entry.get("id") or entry.get("dataset_id"))
            except LanError as exc:
                raise LanProtocolError("手机服务返回了非法数据集 id：" + str(entry.get("id"))) from exc
            if dataset_id in seen:
                continue
            seen.add(dataset_id)
            kind = str(entry.get("kind") or "unknown").strip().lower()
            if kind not in ("session", "calibration"):
                kind = "unknown"
            datasets.append(
                LanDataset(
                    dataset_id=dataset_id,
                    kind=kind,
                    bytes=_as_int(entry.get("bytes")),
                    files=_as_int(entry.get("files")),
                    modified=str(entry.get("modified") or ""),
                )
            )
        return datasets

    def download_dataset(
        self,
        dataset_id: str,
        dest_zip: str | Path,
        progress: DownloadProgress | None = None,
    ) -> Path:
        """GET /api/datasets/{id}.zip：流式写入 dest_zip，返回本地路径。

        失败时删除未完成的 dest_zip；可选 max_download_bytes 防止误拉超大文件。
        """
        dataset_id = validate_dataset_id(dataset_id)
        dest = Path(dest_zip)
        dest.parent.mkdir(parents=True, exist_ok=True)
        url = self.base_url + DOWNLOAD_PATH % urllib.parse.quote(dataset_id, safe="")
        request = self._build_request(url, auth=True, accept="application/zip, application/octet-stream")
        total = 0
        sent = -1
        ok = False
        try:
            response = self._open(request)
            try:
                content_type = (response.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                if content_type not in _ZIP_CONTENT_TYPES:
                    raise LanProtocolError(
                        "下载 %s 失败：服务返回的不是 ZIP（Content-Type: %s）" % (dataset_id, content_type)
                    )
                raw_length = response.headers.get("Content-Length")
                expected = int(raw_length) if raw_length and raw_length.isdigit() else None
                with dest.open("wb") as handle:
                    while True:
                        try:
                            chunk = response.read(CHUNK_SIZE)
                        except (socket.timeout, TimeoutError) as exc:
                            raise self._timeout_error("下载数据集 " + dataset_id) from exc
                        except (http.client.HTTPException, OSError) as exc:
                            raise LanConnectionError(
                                "下载数据集 %s 中断：%s" % (dataset_id, exc)
                            ) from exc
                        if not chunk:
                            break
                        total += len(chunk)
                        if self.max_download_bytes is not None and total > self.max_download_bytes:
                            raise LanError(
                                "数据集过大：%s 超过下载上限 %.1f MB"
                                % (dataset_id, self.max_download_bytes / 1e6)
                            )
                        handle.write(chunk)
                        if progress is not None and (total - sent >= PROGRESS_STEP or (expected and total >= expected)):
                            sent = total
                            progress(total, expected)
                if expected is not None and total != expected:
                    raise LanProtocolError(
                        "下载 %s 不完整：收到 %d / %d 字节" % (dataset_id, total, expected)
                    )
                ok = True
            finally:
                response.close()
        except LanError:
            raise
        except (socket.timeout, TimeoutError) as exc:
            raise self._timeout_error("下载数据集 " + dataset_id) from exc
        except (http.client.HTTPException, OSError) as exc:
            raise LanConnectionError("下载数据集 %s 失败：%s" % (dataset_id, exc)) from exc
        finally:
            if not ok:
                try:
                    dest.unlink()
                except OSError:
                    pass
        return dest

    # -- HTTP 细节 --------------------------------------------------------
    def _build_request(self, url: str, *, auth: bool, accept: str) -> urllib.request.Request:
        headers = {"Accept": accept, "User-Agent": USER_AGENT}
        if auth:
            if not self.token:
                raise LanAuthError("缺少访问码：请输入手机 App 显示的访问码")
            headers[TOKEN_HEADER] = self.token
        return urllib.request.Request(url, headers=headers, method="GET")

    def _open(self, request: urllib.request.Request) -> Any:
        try:
            return urllib.request.urlopen(request, timeout=self.timeout)
        except urllib.error.HTTPError as exc:
            raise self._http_error(exc) from exc
        except urllib.error.URLError as exc:
            raise self._url_error(exc) from exc
        except (socket.timeout, TimeoutError) as exc:
            raise self._timeout_error("连接手机服务") from exc
        except OSError as exc:
            raise LanConnectionError(
                "无法连接手机局域网服务 %s：%s。请确认 IP/端口正确，且手机与 PC 在同一 Wi-Fi。"
                % (self.base_url, exc)
            ) from exc

    def _request_json(self, path: str, *, auth: bool) -> dict[str, Any]:
        request = self._build_request(self.base_url + path, auth=auth, accept="application/json")
        response = self._open(request)
        try:
            try:
                raw = response.read()
            except (socket.timeout, TimeoutError) as exc:
                raise self._timeout_error("读取 " + path) from exc
            except (http.client.HTTPException, OSError) as exc:
                raise LanConnectionError("读取 %s 失败：%s" % (path, exc)) from exc
        finally:
            response.close()
        try:
            data = json.loads(raw.decode("utf-8", "replace"))
        except (UnicodeDecodeError, ValueError) as exc:
            raise LanProtocolError(
                "手机服务返回了无法解析的响应（%s）：请确认 IP/端口指向 SensorLab 局域网服务。" % path
            ) from exc
        if not isinstance(data, dict):
            raise LanProtocolError("手机服务响应格式错误（%s）：期望 JSON 对象" % path)
        return data

    def _expect_schema(self, data: dict[str, Any], context: str) -> None:
        schema = str(data.get("schema") or "")
        if schema != LAN_SCHEMA:
            raise LanProtocolError(
                "%s失败：协议版本不匹配（期望 %s，实际 %s）。请升级 PC 客户端或手机 App。"
                % (context, LAN_SCHEMA, schema or "空")
            )

    def _http_error(self, exc: urllib.error.HTTPError) -> LanError:
        status = int(getattr(exc, "code", 0) or 0)
        detail = self._error_detail(exc)
        suffix = ("：" + detail) if detail else ""
        if status == 400:
            return LanError("请求无效（HTTP 400）" + suffix + "；请检查 IP/端口")
        if status == 401:
            return LanAuthError(
                "访问码不正确（HTTP 401）" + suffix + "；请核对手机 App 显示的访问码"
            )
        if status == 403:
            return LanError("手机端拒绝了请求（HTTP 403）" + suffix)
        if status == 404:
            return LanNotFoundError("远程数据集不存在（HTTP 404）" + suffix + "；请刷新列表后重试")
        if status == 500:
            return LanError("手机端服务内部错误（HTTP 500）" + suffix)
        return LanError("手机服务返回异常响应（HTTP %d）%s" % (status, suffix))

    @staticmethod
    def _error_detail(exc: urllib.error.HTTPError) -> str:
        try:
            raw = exc.read()
            data = json.loads(raw.decode("utf-8", "replace"))
        except Exception:
            return ""
        if isinstance(data, dict):
            return str(data.get("error") or "")
        return ""

    def _url_error(self, exc: urllib.error.URLError) -> LanError:
        reason = getattr(exc, "reason", exc)
        text = str(reason)
        lowered = text.lower()
        if isinstance(reason, (socket.timeout, TimeoutError)) or "timed out" in lowered:
            return self._timeout_error("连接手机服务")
        if isinstance(reason, ConnectionRefusedError) or "refused" in lowered or "10061" in text or "拒绝" in text:
            return LanConnectionError(
                "连接被拒绝：%s 未监听。请确认手机 App 已开启“局域网传输”、IP/端口正确，"
                "且手机与 PC 在同一 Wi-Fi。" % self.base_url
            )
        return LanConnectionError(
            "无法连接手机局域网服务 %s：%s。请确认 IP/端口正确，且手机与 PC 在同一 Wi-Fi。"
            % (self.base_url, text)
        )

    def _timeout_error(self, context: str) -> LanTimeoutError:
        return LanTimeoutError(
            "%s超时（%s，%g 秒）：请确认手机与 PC 在同一 Wi-Fi、IP/端口正确，"
            "手机端服务已开启且未被系统休眠。" % (context, self.base_url, self.timeout)
        )


class LanSource:
    """局域网数据源：LanClient 下载 ZIP -> staging -> transfer.import_zip 入库。"""

    source_id = "lan"

    def __init__(
        self,
        store: ProjectStore,
        client: LanClient,
        keep_zip: bool = False,
    ):
        self.store = store
        self.client = client
        # 是否在导入成功后保留下载的 ZIP（默认删除；保留副本放在 root/_lan_cache）。
        self.keep_zip = bool(keep_zip)

    def list(self) -> list[SourceItem]:
        return [
            SourceItem(
                source_id=self.source_id,
                item_id=dataset.dataset_id,
                label=dataset.label,
                payload=dataset,
            )
            for dataset in self.client.datasets()
        ]

    def _coerce_dataset(self, item: SourceItem | LanDataset | None) -> LanDataset:
        raw: Any = item.payload if isinstance(item, SourceItem) else item
        if not isinstance(raw, LanDataset):
            raise LanError("请选择要导入的局域网数据集")
        validate_dataset_id(raw.dataset_id)
        return raw

    def fetch(
        self,
        item: SourceItem | LanDataset | None = None,
        progress: ProgressCallback | None = None,
    ) -> DatasetRecord:
        dataset = self._coerce_dataset(item)
        dataset_id = validate_dataset_id(dataset.dataset_id)
        stage_root = self.store.root / ("_staging_lan_" + uuid.uuid4().hex)
        stage_root.mkdir(parents=True, exist_ok=True)
        zip_path = stage_root / ("lan_" + dataset_id + ".zip")
        state = {"last": -1}

        def on_download(done: int, total: int | None) -> None:
            if progress is None:
                return
            if total and done < total and done - state["last"] < PROGRESS_STEP:
                return
            state["last"] = done
            if total:
                progress("正在下载 %s：%.1f / %.1f MB" % (dataset_id, done / 1e6, total / 1e6))
            else:
                progress("正在下载 %s：%.1f MB" % (dataset_id, done / 1e6))

        try:
            if progress:
                progress("正在下载数据集 " + dataset_id + " ...")
            self.client.download_dataset(dataset_id, zip_path, progress=on_download)
            if progress:
                progress("正在校验并导入 " + dataset_id + " ...")
            try:
                record = import_zip(self.store, zip_path)
            except zipfile.BadZipFile as exc:
                raise LanError("下载的数据包不是有效 ZIP：" + dataset_id) from exc
            if self.keep_zip:
                cache_dir = self.store.root / "_lan_cache"
                cache_dir.mkdir(parents=True, exist_ok=True)
                shutil.copy2(zip_path, cache_dir / zip_path.name)
            if progress:
                progress("局域网导入完成：" + record.dataset_id)
            return record
        finally:
            shutil.rmtree(stage_root, ignore_errors=True)

    def receipt(self, dataset: str | DatasetRecord) -> dict[str, Any]:
        return read_receipt(self.store, dataset)
