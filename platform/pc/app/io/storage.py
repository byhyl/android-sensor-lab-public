"""云存储（D 通道）抽象与适配器。

统一 StorageProvider 契约（列举/上传/下载/删除/建目录/存在性），为 PC 数据集云同步
（见 cloud_sync.py）与传输中心 D 卡片提供后端：

* LocalFolderProvider：本地/局域网共享目录（用于离线共享与测试，路径严格限制在 root 内）；
* WebDavProvider：标准库 urllib 实现的 WebDAV（PROPFIND/PUT/GET/DELETE/MKCOL/HEAD + Basic Auth）；
* OssProvider / BaiduPanProvider：配置骨架，当前阶段未接入真实服务，调用即抛
  StorageNotConfiguredError（同时是 NotImplementedError），绝不伪造成功。

安全约束：所有 remote_path 均为 provider 根目录相对路径，禁止绝对路径与 ../ 逃逸；
WebDAV 只允许 http(s)，不访问真实外网依赖（测试用本地 fake 服务）。
"""

from __future__ import annotations

import base64
import http.client
import re
import shutil
import socket
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Protocol, runtime_checkable

__all__ = [
    "BaiduPanProvider",
    "LocalFolderProvider",
    "OssProvider",
    "StorageAuthError",
    "StorageConnectionError",
    "StorageError",
    "StorageItem",
    "StorageNotConfiguredError",
    "StorageNotFoundError",
    "StorageProtocolError",
    "StorageProvider",
    "StorageRegistry",
    "StorageTimeoutError",
    "WebDavProvider",
    "join_remote_path",
    "validate_remote_path",
]

USER_AGENT = "SensorLabPC/0.1 (+cloud)"
DOWNLOAD_CHUNK = 64 * 1024
MAX_REMOTE_PATH_LENGTH = 512
PROPFIND_BODY = (
    b'<?xml version="1.0" encoding="utf-8"?>'
    b'<d:propfind xmlns:d="DAV:"><d:prop>'
    b"<d:resourcetype/><d:getcontentlength/><d:getlastmodified/>"
    b"</d:prop></d:propfind>"
)


# ---------------------------------------------------------------------------
# 错误类型：消息均为可直接展示的中文
# ---------------------------------------------------------------------------
class StorageError(RuntimeError):
    """云存储操作错误（路径非法/连接失败/鉴权/404/协议错误等）。"""


class StorageConnectionError(StorageError):
    """无法建立连接（地址错误、服务未启动、网络不通）。"""


class StorageTimeoutError(StorageConnectionError):
    """请求/下载超时。"""


class StorageAuthError(StorageError):
    """认证失败（HTTP 401）。"""


class StorageNotFoundError(StorageError):
    """远程路径不存在（HTTP 404 / 本地不存在）。"""


class StorageProtocolError(StorageError):
    """远端响应不符合预期（XML 非法、非 multistatus、下载不完整等）。"""


class StorageNotConfiguredError(StorageError, NotImplementedError):
    """适配器尚未接入（OSS/百度网盘等需凭据的服务，当前不伪造成功）。"""


# ---------------------------------------------------------------------------
# 数据模型与路径安全
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class StorageItem:
    """远程存储中的一个文件或目录（remote_path 为 provider 根相对路径）。"""

    remote_path: str
    name: str = ""
    size: int = 0
    is_dir: bool = False
    modified: str = ""

    @property
    def label(self) -> str:
        if self.is_dir:
            return "[目录] " + (self.remote_path or "/")
        parts = [self.remote_path or self.name]
        if self.size > 0:
            parts.append(_format_size(self.size))
        if self.modified:
            parts.append(self.modified)
        return " · ".join(parts)


def _format_size(size: int) -> str:
    if size >= 1024 * 1024 * 1024:
        return "%.2f GB" % (size / (1024.0 ** 3))
    if size >= 1024 * 1024:
        return "%.2f MB" % (size / (1024.0 ** 2))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % int(size)


def _iso_from_timestamp(timestamp: float) -> str:
    try:
        return datetime.fromtimestamp(timestamp, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    except (OSError, OverflowError, ValueError):
        return ""


def validate_remote_path(remote_path: Any, *, allow_empty: bool = True) -> str:
    """校验 provider 根相对路径，返回规范化文本（不含首尾 /）。

    拒绝绝对路径、盘符、../ 与 . 片段、反斜杠、空片段与控制字符，防止路径穿越。
    """
    text = str(remote_path if remote_path is not None else "").strip()
    if not text:
        if allow_empty:
            return ""
        raise StorageError("远程路径不能为空")
    if len(text) > MAX_REMOTE_PATH_LENGTH:
        raise StorageError("远程路径过长（上限 %d 字符）" % MAX_REMOTE_PATH_LENGTH)
    if "\x00" in text or "\n" in text or "\r" in text:
        raise StorageError("远程路径包含非法字符：" + repr(text[:64]))
    if "\\" in text:
        raise StorageError("远程路径不能包含反斜杠（请用 / 分隔）：" + text)
    if text.startswith("/") or text.startswith("~"):
        raise StorageError("远程路径不能是绝对路径：" + text)
    if re.match(r"^[A-Za-z]:", text):
        raise StorageError("远程路径不能包含盘符：" + text)
    if text.endswith("/"):
        # 容忍单个结尾 / 作为目录标记；其余空片段仍拒绝。
        text = text[:-1]
        if not text:
            if allow_empty:
                return ""
            raise StorageError("远程路径不能为空")
    segments = text.split("/")
    for segment in segments:
        if segment in ("", ".", ".."):
            raise StorageError("远程路径包含非法片段（禁止 ./.. 与空目录）：" + text)
    return "/".join(segments)


def join_remote_path(prefix: str, name: str) -> str:
    """拼接 provider 根相对路径（prefix 可为空），结果经过白名单校验。"""
    left = validate_remote_path(prefix)
    right = validate_remote_path(name)
    if not left:
        result = right
    elif not right:
        result = left
    else:
        result = left + "/" + right
    return validate_remote_path(result)


# ---------------------------------------------------------------------------
# Provider 契约与注册表
# ---------------------------------------------------------------------------
@runtime_checkable
class StorageProvider(Protocol):
    """云存储 provider 统一契约；remote_path 均为 provider 根相对路径。"""

    provider_id: str
    name: str

    def list(self, prefix: str = "") -> list[StorageItem]: ...

    def upload(self, local_path: str | Path, remote_path: str) -> StorageItem: ...

    def download(self, remote_path: str, dest: str | Path) -> Path: ...

    def delete(self, remote_path: str) -> bool: ...

    def mkdir(self, remote_path: str) -> StorageItem: ...

    def exists(self, remote_path: str) -> bool: ...


class StorageRegistry:
    """Provider 注册表：按 provider_id 注册/查找/列出。"""

    def __init__(self, providers: list[StorageProvider] | None = None) -> None:
        self._providers: dict[str, StorageProvider] = {}
        for provider in providers or []:
            self.register(provider)

    def register(self, provider: StorageProvider, *, replace: bool = False) -> StorageProvider:
        provider_id = str(getattr(provider, "provider_id", "") or "").strip()
        if not provider_id:
            raise StorageError("存储 provider 缺少 provider_id")
        if provider_id in self._providers and not replace:
            raise StorageError("存储 provider 已注册：" + provider_id + "（如需替换请传 replace=True）")
        self._providers[provider_id] = provider
        return provider

    def unregister(self, provider_id: str) -> bool:
        return self._providers.pop(str(provider_id or "").strip(), None) is not None

    def get(self, provider_id: str) -> StorageProvider:
        key = str(provider_id or "").strip()
        if key not in self._providers:
            available = "、".join(self.ids()) or "（空）"
            raise StorageError("未找到存储 provider：" + (key or "（空）") + "；已注册：" + available)
        return self._providers[key]

    def find(self, provider_id: str) -> StorageProvider:
        """get 的别名，便于按语义调用。"""
        return self.get(provider_id)

    def lookup(self, provider_id: str) -> StorageProvider:
        """get 的别名（查找语义）。"""
        return self.get(provider_id)

    def list(self) -> list[StorageProvider]:
        return list(self._providers.values())

    def ids(self) -> list[str]:
        return list(self._providers.keys())

    def __contains__(self, provider_id: object) -> bool:
        return str(provider_id) in self._providers

    def __len__(self) -> int:
        return len(self._providers)

    def __iter__(self):
        return iter(self._providers.values())


class _ProviderBase:
    provider_id = "base"
    name = "存储"

    def __repr__(self) -> str:
        pid = str(getattr(self, "provider_id", "provider"))
        return "%s(provider_id=%r)" % (type(self).__name__, pid)


# ---------------------------------------------------------------------------
# 本地文件夹（离线共享 / 测试）
# ---------------------------------------------------------------------------
class LocalFolderProvider(_ProviderBase):
    """本地目录 Provider：安全地把共享目录包装成 StorageProvider。"""

    provider_id = "local"
    name = "本地文件夹"

    def __init__(self, root: str | Path, *, create: bool = True):
        raw = str(root if root is not None else "").strip()
        if not raw:
            raise StorageError("本地共享目录不能为空")
        self._configured_root = Path(raw).expanduser()
        self._create = bool(create)
        self._root = self._resolve_root()

    def _resolve_root(self) -> Path:
        root = self._configured_root
        try:
            if self._create:
                root.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            raise StorageError("无法创建本地共享目录：%s（%s）" % (root, exc)) from exc
        if not root.exists():
            if self._create:
                raise StorageError("本地共享目录不存在：" + str(root))
            raise StorageError("本地共享目录不存在：" + str(root))
        if not root.is_dir():
            raise StorageError("本地共享目录不是文件夹：" + str(root))
        try:
            return root.resolve()
        except OSError as exc:
            raise StorageError("无法解析本地共享目录：" + str(root)) from exc

    @property
    def root(self) -> Path:
        return self._root

    def __repr__(self) -> str:
        return "LocalFolderProvider(%r)" % str(self._root)

    def _resolve(self, remote_path: str, *, allow_empty: bool = True) -> Path:
        normalized = validate_remote_path(remote_path, allow_empty=allow_empty)
        target = (self._root / normalized) if normalized else self._root
        try:
            resolved = target.resolve()
        except OSError as exc:
            raise StorageError("无法解析本地路径：" + str(remote_path)) from exc
        if resolved != self._root and self._root not in resolved.parents:
            raise StorageError("存储路径越界（禁止访问共享根目录之外）：" + str(remote_path))
        return resolved

    def _item_for(self, path: Path, *, is_dir: bool | None = None, size: int = 0, modified: str = "") -> StorageItem:
        try:
            relative = path.relative_to(self._root).as_posix()
        except ValueError:
            relative = path.name
        directory = path.is_dir() if is_dir is None else is_dir
        if not modified and path.exists():
            try:
                modified = _iso_from_timestamp(path.stat().st_mtime)
            except OSError:
                modified = ""
        return StorageItem(
            remote_path=relative,
            name=path.name,
            size=0 if directory else int(size),
            is_dir=directory,
            modified=modified,
        )

    # -- StorageProvider --------------------------------------------------
    def list(self, prefix: str = "") -> list[StorageItem]:
        normalized = validate_remote_path(prefix)
        target = self._resolve(normalized)
        if not target.exists():
            raise StorageNotFoundError("远程目录不存在：" + (normalized or "/"))
        if not target.is_dir():
            raise StorageError("远程路径不是目录：" + normalized)
        items: list[StorageItem] = []
        try:
            children = sorted(target.iterdir(), key=lambda item: (not item.is_dir(), item.name.lower()))
        except OSError as exc:
            raise StorageError("读取本地共享目录失败：%s（%s）" % (target, exc)) from exc
        for child in children:
            is_dir = child.is_dir()
            size = 0
            modified = ""
            try:
                stat = child.stat()
                modified = _iso_from_timestamp(stat.st_mtime)
                size = 0 if is_dir else stat.st_size
            except OSError:
                pass
            items.append(self._item_for(child, is_dir=is_dir, size=size, modified=modified))
        return items

    def upload(self, local_path: str | Path, remote_path: str) -> StorageItem:
        local = Path(str(local_path)).expanduser()
        if not local.is_file():
            raise StorageError("本地文件不存在或不是文件：" + str(local_path))
        normalized = validate_remote_path(remote_path)
        if not normalized or str(remote_path).endswith("/"):
            normalized = join_remote_path(normalized, local.name)
        target = self._resolve(normalized, allow_empty=False)
        if target.is_dir():
            normalized = join_remote_path(normalized, local.name)
            target = self._resolve(normalized, allow_empty=False)
        try:
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(local, target)
            stat = target.stat()
        except OSError as exc:
            raise StorageError("上传到本地共享目录失败：%s（%s）" % (normalized, exc)) from exc
        return self._item_for(target, is_dir=False, size=stat.st_size)

    def download(self, remote_path: str, dest: str | Path) -> Path:
        source = self._resolve(remote_path, allow_empty=False)
        if not source.exists() or not source.is_file():
            raise StorageNotFoundError("远程文件不存在：" + str(remote_path))
        destination = Path(str(dest))
        try:
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, destination)
        except OSError as exc:
            raise StorageError("下载本地共享文件失败：%s（%s）" % (remote_path, exc)) from exc
        return destination

    def delete(self, remote_path: str) -> bool:
        normalized = validate_remote_path(remote_path, allow_empty=False)
        target = self._resolve(normalized, allow_empty=False)
        if not target.exists():
            return False
        try:
            if target.is_dir():
                try:
                    next(target.iterdir())
                except StopIteration:
                    target.rmdir()
                else:
                    raise StorageError("只能删除空目录（目录非空）：" + normalized)
            else:
                target.unlink()
        except OSError as exc:
            raise StorageError("删除失败：%s（%s）" % (normalized, exc)) from exc
        return True

    def mkdir(self, remote_path: str) -> StorageItem:
        normalized = validate_remote_path(remote_path)
        target = self._resolve(normalized)
        if target.exists():
            if target.is_dir():
                return self._item_for(target, is_dir=True)
            raise StorageError("已存在同名文件，无法创建目录：" + normalized)
        try:
            target.mkdir(parents=True)
        except OSError as exc:
            raise StorageError("创建目录失败：%s（%s）" % (normalized or "/", exc)) from exc
        return self._item_for(target, is_dir=True)

    def exists(self, remote_path: str) -> bool:
        normalized = validate_remote_path(remote_path)
        return self._resolve(normalized).exists()


# ---------------------------------------------------------------------------
# WebDAV（urllib 实现；Basic Auth）
# ---------------------------------------------------------------------------
class WebDavProvider(_ProviderBase):
    """标准 WebDAV Provider：PROPFIND 列表、PUT/GET/DELETE/MKCOL/HEAD。"""

    provider_id = "webdav"
    name = "WebDAV"

    def __init__(self, base_url: str, username: str = "", password: str = "", timeout: float = 10.0):
        raw = str(base_url or "").strip()
        if not raw:
            raise StorageError("WebDAV 地址不能为空（示例：https://dav.example.com/remote.php/dav/files/user/）")
        parsed = urllib.parse.urlsplit(raw)
        if parsed.scheme not in ("http", "https"):
            raise StorageError("WebDAV 地址必须以 http:// 或 https:// 开头：" + raw)
        if not parsed.netloc:
            raise StorageError("WebDAV 地址缺少主机名：" + raw)
        self._origin = "%s://%s" % (parsed.scheme, parsed.netloc)
        self._base_path = urllib.parse.unquote(parsed.path or "").rstrip("/")
        self.username = str(username or "")
        self.password = str(password or "")
        self.timeout = float(timeout)
        self._auth_header = ""
        if self.username or self.password:
            token = base64.b64encode((self.username + ":" + self.password).encode("utf-8")).decode("ascii")
            self._auth_header = "Basic " + token

    # -- 基础信息 ---------------------------------------------------------
    @property
    def base_url(self) -> str:
        return self._origin + urllib.parse.quote(self._base_path, safe="/")

    def __repr__(self) -> str:
        return "WebDavProvider(%r)" % self.base_url

    # -- 公共 API ---------------------------------------------------------
    def list(self, prefix: str = "") -> list[StorageItem]:
        """PROPFIND Depth:1 列举目录；返回相对 provider 根目录的条目。"""
        normalized = validate_remote_path(prefix)
        url = self._build_url(normalized, collection=True)
        with self._open(
            "PROPFIND",
            url,
            data=PROPFIND_BODY,
            headers={"Depth": "1", "Content-Type": "application/xml; charset=utf-8"},
        ) as response:
            status = int(getattr(response, "status", 0) or 0)
            raw = self._read_all(response, "PROPFIND", limit=4 * 1024 * 1024)
        if status not in (200, 207):
            raise StorageProtocolError("WebDAV PROPFIND 返回异常状态：HTTP %d" % status)
        return self._parse_multistatus(raw, normalized)

    def upload(self, local_path: str | Path, remote_path: str) -> StorageItem:
        """PUT 上传本地文件（流式，带 Content-Length）。"""
        local = Path(str(local_path)).expanduser()
        if not local.is_file():
            raise StorageError("本地文件不存在或不是文件：" + str(local_path))
        normalized = validate_remote_path(remote_path)
        if not normalized or str(remote_path).endswith("/"):
            normalized = join_remote_path(normalized, local.name)
        normalized = validate_remote_path(normalized, allow_empty=False)
        # 预检连接/鉴权：服务器可能在 PUT 中途返回 401/403 并关闭连接，
        # 客户端此时只会看到连接中断；先用 HEAD 根目录把鉴权/网络错误提前映射成中文错误。
        try:
            self.exists("")
        except (StorageAuthError, StorageTimeoutError, StorageConnectionError):
            raise
        except StorageError:
            pass  # 服务端可能不支持 HEAD 根目录，继续尝试 PUT
        try:
            size = local.stat().st_size
        except OSError as exc:
            raise StorageError("读取本地文件失败：%s（%s）" % (local, exc)) from exc
        url = self._build_url(normalized)
        headers = {"Content-Type": "application/octet-stream", "Content-Length": str(size)}
        try:
            with local.open("rb") as handle:
                with self._open("PUT", url, data=handle, headers=headers) as response:
                    status = int(getattr(response, "status", 0) or 0)
                    if status not in (200, 201, 204):
                        raise StorageProtocolError("WebDAV PUT 返回异常状态：HTTP %d" % status)
        except OSError as exc:
            raise StorageError("读取本地文件失败：%s（%s）" % (local, exc)) from exc
        return StorageItem(remote_path=normalized, name=local.name, size=size, is_dir=False)

    def download(self, remote_path: str, dest: str | Path) -> Path:
        """GET 下载远程文件到本地 dest（流式，校验 Content-Length）。"""
        normalized = validate_remote_path(remote_path, allow_empty=False)
        destination = Path(str(dest))
        try:
            destination.parent.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            raise StorageError("无法创建下载目录：%s（%s）" % (destination.parent, exc)) from exc
        url = self._build_url(normalized)
        total = 0
        ok = False
        try:
            with self._open("GET", url, headers={"Accept": "application/octet-stream"}) as response:
                expected = self._content_length(response)
                with destination.open("wb") as handle:
                    while True:
                        try:
                            chunk = response.read(DOWNLOAD_CHUNK)
                        except (socket.timeout, TimeoutError) as exc:
                            raise self._timeout_error("下载 " + normalized) from exc
                        except (http.client.HTTPException, OSError) as exc:
                            raise StorageConnectionError(
                                "下载远程文件中断：%s（%s）" % (normalized, exc)
                            ) from exc
                        if not chunk:
                            break
                        total += len(chunk)
                        handle.write(chunk)
                if expected is not None and total != expected:
                    raise StorageProtocolError(
                        "下载 %s 不完整：收到 %d / %d 字节" % (normalized, total, expected)
                    )
            ok = True
        finally:
            if not ok:
                try:
                    destination.unlink()
                except OSError:
                    pass
        return destination

    def delete(self, remote_path: str) -> bool:
        normalized = validate_remote_path(remote_path, allow_empty=False)
        url = self._build_url(normalized)
        try:
            with self._open("DELETE", url) as response:
                status = int(getattr(response, "status", 0) or 0)
                if status not in (200, 204):
                    raise StorageProtocolError("WebDAV DELETE 返回异常状态：HTTP %d" % status)
        except StorageNotFoundError:
            return False
        return True

    def mkdir(self, remote_path: str) -> StorageItem:
        """MKCOL 创建目录（自动补建缺失的父目录）。"""
        normalized = validate_remote_path(remote_path, allow_empty=False)
        current = ""
        for segment in normalized.split("/"):
            current = segment if not current else current + "/" + segment
            if self.exists(current):
                continue
            url = self._build_url(current, collection=True)
            try:
                with self._open("MKCOL", url, headers={"Content-Length": "0"}) as response:
                    status = int(getattr(response, "status", 0) or 0)
                if status not in (200, 201, 204):
                    raise StorageProtocolError("WebDAV MKCOL 返回异常状态：HTTP %d" % status)
            except StorageError:
                # 并发创建/部分服务端对已存在目录返回 405：确认存在则继续。
                if not self.exists(current):
                    raise
        return StorageItem(remote_path=normalized, name=normalized.rsplit("/", 1)[-1], is_dir=True)

    def exists(self, remote_path: str) -> bool:
        normalized = validate_remote_path(remote_path)
        url = self._build_url(normalized)
        try:
            with self._open("HEAD", url) as response:
                status = int(getattr(response, "status", 0) or 0)
                return 200 <= status < 300
        except StorageNotFoundError:
            return False

    # -- URL / HTTP -------------------------------------------------------
    def _build_url(self, remote_path: str, *, collection: bool = False) -> str:
        path = self._base_path
        if remote_path:
            path = path + "/" + remote_path
        if collection:
            path = path.rstrip("/") + "/"
        if not path.startswith("/"):
            path = "/" + path
        return self._origin + urllib.parse.quote(path, safe="/")

    def _open(
        self,
        method: str,
        url: str,
        data: Any = None,
        headers: dict[str, str] | None = None,
    ) -> Any:
        all_headers: dict[str, str] = {"User-Agent": USER_AGENT, "Accept": "*/*"}
        if self._auth_header:
            all_headers["Authorization"] = self._auth_header
        if headers:
            all_headers.update(headers)
        request = urllib.request.Request(url, data=data, headers=all_headers, method=method)
        try:
            return urllib.request.urlopen(request, timeout=self.timeout)
        except urllib.error.HTTPError as exc:
            raise self._http_error(exc) from exc
        except urllib.error.URLError as exc:
            raise self._url_error(exc) from exc
        except (socket.timeout, TimeoutError) as exc:
            raise self._timeout_error(method + " " + url) from exc
        except OSError as exc:
            raise StorageConnectionError(
                "无法连接 WebDAV 服务 %s：%s。请检查 URL、网络与服务器状态。" % (self._origin, exc)
            ) from exc

    @staticmethod
    def _content_length(response: Any) -> int | None:
        raw = response.headers.get("Content-Length")
        try:
            return int(raw) if raw is not None else None
        except (TypeError, ValueError):
            return None

    def _read_all(self, response: Any, context: str, *, limit: int | None = None) -> bytes:
        try:
            raw = response.read()
        except (socket.timeout, TimeoutError) as exc:
            raise self._timeout_error(context) from exc
        except (http.client.HTTPException, OSError) as exc:
            raise StorageConnectionError("读取 WebDAV 响应失败（%s）：%s" % (context, exc)) from exc
        if limit is not None and len(raw) > limit:
            raise StorageProtocolError("WebDAV %s 响应过大（%d 字节 > 上限 %d）" % (context, len(raw), limit))
        return raw

    def _parse_multistatus(self, raw: bytes, prefix: str) -> list[StorageItem]:
        try:
            root = ET.fromstring(raw)
        except ET.ParseError as exc:
            snippet = raw[:120].decode("utf-8", "replace") if isinstance(raw, bytes) else str(raw)[:120]
            raise StorageProtocolError("WebDAV 返回的 PROPFIND 响应不是合法 XML：" + snippet) from exc
        if _local_name(root.tag) != "multistatus":
            raise StorageProtocolError(
                "WebDAV 返回的不是 multistatus 响应（根节点：%s）" % _local_name(root.tag)
            )
        prefix_norm = prefix.strip("/")
        items: list[StorageItem] = []
        seen: set[str] = set()
        for response in _children(root, "response"):
            href = ""
            for href_node in _children(response, "href"):
                href = (href_node.text or "").strip()
                if href:
                    break
            if not href:
                continue
            relative = self._href_to_relative(href)
            if relative is None or not relative:
                continue
            if relative == prefix_norm:
                continue
            if prefix_norm and not relative.startswith(prefix_norm + "/"):
                continue
            if relative in seen:
                continue
            seen.add(relative)
            is_dir = _has_collection(response)
            size = 0 if is_dir else _int_text(_first_text(response, "getcontentlength"))
            modified = _first_text(response, "getlastmodified") or ""
            items.append(
                StorageItem(
                    remote_path=relative,
                    name=relative.rsplit("/", 1)[-1],
                    size=size,
                    is_dir=is_dir,
                    modified=modified,
                )
            )
        return items

    def _href_to_relative(self, href: str) -> str | None:
        parsed = urllib.parse.urlsplit(href)
        path = urllib.parse.unquote(parsed.path or "")
        path = path.rstrip("/")
        base = self._base_path
        if base:
            if path == base:
                return ""
            if path.startswith(base + "/"):
                return path[len(base) + 1:]
            return None
        return path.lstrip("/")

    def _http_error(self, exc: urllib.error.HTTPError) -> StorageError:
        status = int(getattr(exc, "code", 0) or 0)
        detail = _http_error_detail(exc)
        suffix = ("：" + detail) if detail else ""
        if status == 401:
            return StorageAuthError("WebDAV 认证失败（HTTP 401）：请检查用户名/密码" + suffix)
        if status == 403:
            return StorageError("WebDAV 拒绝访问（HTTP 403）" + suffix)
        if status == 404:
            return StorageNotFoundError("远程路径不存在（HTTP 404）" + suffix)
        if status == 405:
            return StorageError("WebDAV 服务不支持该操作（HTTP 405）" + suffix)
        if status == 409:
            return StorageError("WebDAV 目录冲突（HTTP 409）：父目录可能不存在，请先创建目录" + suffix)
        if status == 507:
            return StorageError("WebDAV 远程空间不足（HTTP 507）" + suffix)
        if status >= 500:
            return StorageError("WebDAV 服务端错误（HTTP %d）%s" % (status, suffix))
        return StorageError("WebDAV 请求失败（HTTP %d）%s" % (status, suffix))

    def _url_error(self, exc: urllib.error.URLError) -> StorageError:
        reason = getattr(exc, "reason", exc)
        text = str(reason)
        lowered = text.lower()
        if isinstance(reason, (socket.timeout, TimeoutError)) or "timed out" in lowered:
            return self._timeout_error("连接 WebDAV")
        if (
            isinstance(reason, ConnectionRefusedError)
            or "refused" in lowered
            or "10061" in text
            or "拒绝" in text
        ):
            return StorageConnectionError(
                "连接被拒绝：WebDAV 服务 %s 未监听。请检查地址/端口与服务状态。" % self._origin
            )
        return StorageConnectionError(
            "无法连接 WebDAV 服务 %s：%s。请检查 URL、网络与服务器状态。" % (self._origin, text)
        )

    def _timeout_error(self, context: str) -> StorageTimeoutError:
        return StorageTimeoutError(
            "%s超时（%s，%g 秒）：请检查 WebDAV 地址、网络与服务器状态。"
            % (context, self._origin, self.timeout)
        )


# ---------------------------------------------------------------------------
# OSS / 百度网盘：配置骨架（未接入，不伪造成功）
# ---------------------------------------------------------------------------
class OssProvider(_ProviderBase):
    """阿里云 OSS 适配骨架。

    官方计划 D 通道以 OSS 为主；当前阶段没有 Bucket/AccessKey，因此只保留配置骨架：
    任何存储操作都会抛 StorageNotConfiguredError（同时是 NotImplementedError），不会伪造成功。
    后续接入点：pc/app/io/storage.py::OssProvider（oss2 SDK 或标准库签名实现）。
    """

    provider_id = "oss"
    name = "阿里云 OSS"
    CONFIG_FIELDS = ("bucket", "endpoint", "access_key_id", "access_key_secret", "prefix")

    def __init__(
        self,
        bucket: str = "",
        endpoint: str = "",
        access_key_id: str = "",
        access_key_secret: str = "",
        prefix: str = "",
    ):
        self.bucket = str(bucket or "").strip()
        self.endpoint = str(endpoint or "").strip()
        self.access_key_id = str(access_key_id or "").strip()
        self.access_key_secret = str(access_key_secret or "").strip()
        self.prefix = str(prefix or "").strip().strip("/")

    @property
    def configured(self) -> bool:
        return bool(self.bucket and self.endpoint and self.access_key_id and self.access_key_secret)

    def _not_ready(self, action: str) -> StorageNotConfiguredError:
        state = "已配置" if self.configured else "待配置"
        return StorageNotConfiguredError(
            "阿里云 OSS「%s」尚未接入（凭据%s）：当前仅支持本地文件夹/WebDAV；OSS 需配置 "
            "bucket/endpoint/access_key_id/access_key_secret，后续接入点 pc/app/io/storage.py::OssProvider，"
            "不会伪造上传成功。" % (action, state)
        )

    def list(self, prefix: str = "") -> list[StorageItem]:
        raise self._not_ready("列举对象")

    def upload(self, local_path: str | Path, remote_path: str) -> StorageItem:
        raise self._not_ready("上传对象")

    def download(self, remote_path: str, dest: str | Path) -> Path:
        raise self._not_ready("下载对象")

    def delete(self, remote_path: str) -> bool:
        raise self._not_ready("删除对象")

    def mkdir(self, remote_path: str) -> StorageItem:
        raise self._not_ready("创建目录")

    def exists(self, remote_path: str) -> bool:
        raise self._not_ready("查询对象")


class BaiduPanProvider(_ProviderBase):
    """百度网盘适配骨架（可选通道）。

    需要 OAuth 2.0 AppKey/AppSecret 授权后换取 access_token，并按其开放平台接口实现；
    当前无凭据，因此只保留配置骨架，操作抛 StorageNotConfiguredError，不伪造成功。
    """

    provider_id = "baidu"
    name = "百度网盘"
    CONFIG_FIELDS = ("app_key", "app_secret", "access_token", "refresh_token", "prefix")

    def __init__(
        self,
        app_key: str = "",
        app_secret: str = "",
        access_token: str = "",
        refresh_token: str = "",
        prefix: str = "",
    ):
        self.app_key = str(app_key or "").strip()
        self.app_secret = str(app_secret or "").strip()
        self.access_token = str(access_token or "").strip()
        self.refresh_token = str(refresh_token or "").strip()
        self.prefix = str(prefix or "").strip().strip("/")

    @property
    def configured(self) -> bool:
        return bool(self.app_key and self.app_secret and self.access_token)

    def _not_ready(self, action: str) -> StorageNotConfiguredError:
        state = "已配置" if self.configured else "待配置"
        return StorageNotConfiguredError(
            "百度网盘「%s」尚未接入（凭据%s）：需 OAuth 2.0 AppKey/AppSecret 与 access_token，"
            "后续接入点 pc/app/io/storage.py::BaiduPanProvider，不会伪造上传成功。" % (action, state)
        )

    def list(self, prefix: str = "") -> list[StorageItem]:
        raise self._not_ready("列举文件")

    def upload(self, local_path: str | Path, remote_path: str) -> StorageItem:
        raise self._not_ready("上传文件")

    def download(self, remote_path: str, dest: str | Path) -> Path:
        raise self._not_ready("下载文件")

    def delete(self, remote_path: str) -> bool:
        raise self._not_ready("删除文件")

    def mkdir(self, remote_path: str) -> StorageItem:
        raise self._not_ready("创建目录")

    def exists(self, remote_path: str) -> bool:
        raise self._not_ready("查询文件")


# ---------------------------------------------------------------------------
# XML / HTTP 辅助
# ---------------------------------------------------------------------------
def _local_name(tag: Any) -> str:
    text = str(tag or "")
    return text.rsplit("}", 1)[-1]


def _children(element: Any, name: str) -> list[Any]:
    return [child for child in list(element) if _local_name(child.tag) == name]


def _first_text(element: Any, name: str) -> str:
    for node in element.iter():
        if _local_name(node.tag) == name and node.text:
            return node.text.strip()
    return ""


def _has_collection(response: Any) -> bool:
    for node in response.iter():
        if _local_name(node.tag) == "resourcetype":
            for child in list(node):
                if _local_name(child.tag) == "collection":
                    return True
    return False


def _int_text(text: str) -> int:
    try:
        return max(int(text), 0)
    except (TypeError, ValueError):
        return 0


def _http_error_detail(exc: urllib.error.HTTPError) -> str:
    try:
        raw = exc.read()
    except Exception:
        return ""
    if not raw:
        return ""
    text = raw.decode("utf-8", "replace").strip()
    text = re.sub(r"\s+", " ", text)
    return text[:200]
