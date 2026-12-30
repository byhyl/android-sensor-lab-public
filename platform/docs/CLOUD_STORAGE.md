# D 通道云存储（PC）

> 目标：把项目库中的会话/标定数据上传到云端，或从云端下载 ZIP 后导入项目库。
> 当前交付：通用 StorageProvider 抽象 + LocalFolder + WebDAV 可用适配器 + CloudSync；
> OSS / 百度网盘因缺少凭据只提供配置骨架与接入点，不会伪造成功。

## 1. 组件

| 文件 | 内容 |
|---|---|
| pc/app/io/storage.py | StorageItem / StorageError / StorageProvider / StorageRegistry / LocalFolderProvider / WebDavProvider / OssProvider / BaiduPanProvider 骨架 |
| pc/app/io/cloud_sync.py | CloudSync：数据集打包 ZIP、上传、下载、import_zip、sync_log.jsonl |
| pc/app/ui/transfer_center.py | 传输中心 D 卡片：Provider 选择、配置、连接、远程列表、上传选中数据集、下载并导入 |

## 2. StorageProvider 契约

~~~python
class StorageProvider(Protocol):
    provider_id: str
    name: str
    def list(self, prefix: str = "") -> list[StorageItem]: ...
    def upload(self, local_path, remote_path) -> StorageItem: ...
    def download(self, remote_path, dest) -> Path: ...
    def delete(self, remote_path) -> bool: ...
    def mkdir(self, remote_path) -> StorageItem: ...
    def exists(self, remote_path) -> bool: ...
~~~

- remote_path 统一为 provider 根相对路径；拒绝绝对路径、盘符、反斜杠、~、..、空片段；
- 错误统一 StorageError 中文消息（连接/超时/鉴权/不存在/协议/未配置）；
- Registry 负责注册与查找，UI 和 CloudSync 均依赖抽象，不依赖具体实现。

## 3. 已实现 Provider

### LocalFolderProvider(root)
- 用于离线共享/测试：上传复制文件、下载复制文件、列表、删除空目录、mkdir、exists；
- root 边界校验，拒绝 ../ 与符号链接逃逸。

### WebDavProvider(base_url, username, password)
- 纯 urllib：PROPFIND 列表、PUT 上传、GET 下载、DELETE、MKCOL、HEAD；
- Basic Auth；只接受 http(s)；XML 解析 namespace 无关；
- 401/403/404/405/409/507/5xx/超时/连接失败映射中文错误；
- 限制：HTTPS 自签证书不支持；上传前 HEAD 预检；无断点续传/分块。

### OssProvider / BaiduPanProvider（骨架）
- 提供配置字段（OSS：bucket/endpoint/AK/SK；Baidu：app_key/app_secret/access_token）；
- 未配置或调用时抛 StorageNotConfiguredError，明确提示“需配置凭据/尚未接入”；
- 接入方式：实现同一 StorageProvider 的 6 个方法即可被 Registry/CloudSync/UI 复用。

## 4. CloudSync 流程

上传：
1. 选择已导入项目库的数据集；
2. 打包为 ZIP（顶层 {dataset_id}/，排除旧回执/符号链接，计算 SHA-256）；
3. provider.upload(ZIP, remote_prefix/dataset_id.zip)；
4. 写 sync_log.jsonl（方向/数据集/Provider/远程路径/大小/SHA/时间/状态）。

下载：
1. 远程列表选择 ZIP；
2. 下载到 ProjectStore.root/_cloud_* staging；
3. 复用 transfer.import_zip 做路径穿越校验/类型识别/import_receipt；
4. 清理 staging，刷新数据集列表。

## 5. UI（传输中心 D 卡片）

- Provider：本地文件夹 / WebDAV；OSS/百度显示“需配置凭据（后续）”且禁用操作；
- 配置：本地目录+浏览；WebDAV URL/账号/密码（掩码）+ 远程前缀；
- 连接/测试、刷新远程列表、上传选中数据集、下载并导入；
- 所有网络/打包在 QThread，不阻塞 UI；错误中文提示。

## 6. 测试

- PC 单测：61 passed（含 storage 8 + WebDAV 7 + CloudSync）；
- UI smoke 5 页通过；
- fake WebDAV server 覆盖 PROPFIND/PUT/GET/DELETE/MKCOL/HEAD/Basic Auth/401/404/409/非法 XML/端到端 CloudSync。

## 7. 后续接入

1. OSS：官方主通道，建议用 OSS V4 签名或 oss2 SDK，实现 PUT/GET/HEAD/DELETE/LIST；
2. 百度网盘：OAuth2 → access/refresh token，按开放平台文件 API 实现；可选通道；
3. 凭据存储：系统凭据管理器/密码库，不入库；
4. 大文件：分块、断点续传、重试、并发限制；
5. 同步记录：轮转/去重/重试队列；云端目录导航。
