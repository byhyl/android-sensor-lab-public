# 边端传输协议 sensorlab.transfer/v1（草案）

目标：手机采集数据 → PC 的安全、可校验、可断点续传导入；支持回传标定结果/轨迹/报告。

## manifest.json

{
  "schema": "sensorlab.transfer/v1",
  "dataset_id": "DS_20200101_120001",
  "kind": "session | calib_capture | export_bundle",
  "created_utc": "2020-01-01T12:00:01Z",
  "device": {"model": "DemoPhone", "android": 36, "app_version": "1.3.0"},
  "compression": "zstd | zip | none",
  "chunk_size": 8388608,
  "files": [
    {"path": "images/IMG_0001.png", "size": 123456, "sha256": "..."},
    {"path": "imu.csv", "size": 44435, "sha256": "..."}
  ],
  "total_bytes": 123456789,
  "manifest_sha256": "..."
}

## 流程

1. 列表：PC 请求数据集列表（USB/ADB 或 LAN 服务）；
2. 清单：拿到 manifest，校验 schema；
3. 断点：比对本地已存在文件 SHA-256，生成缺失列表；
4. 分块传输：chunk 级确认，失败重试（指数退避）；
5. 逐文件校验 SHA-256；
6. 原子提交：写入 temp 目录，全部成功后再 rename 到项目目录；
7. 回执：生成 import_receipt.json（源 manifest 哈希、导入时间、校验结果）；
8. 可选清理：用户确认后删除手机端已导入副本（默认不删）。

## 传输通道

| 通道 | 实现 | 需要 |
|---|---|---|
| A USB/ADB | PC 调 adb 枚举/拉取，或设备侧 ADB 文件 | USB 调试授权 |
| B 局域网 | 手机本地 HTTP（一次性 token）/ PC 服务；MVP 协议见 LAN_PROTOCOL.md | INTERNET 权限（Android 本地 socket 也需要） |
| C ZIP/SAF | App 导出 ZIP；PC 导入 | 无 |
| D 云存储 | StorageProvider: OSS（主）/WebDAV/百度网盘（可选） | 账号 + 网络 |

## 安全

- 文件路径白名单（不允许 ../ 或绝对路径）；
- 清单签名（可选）：PC/手机用账号 entitlement 派生会话密钥做 HMAC；
- 局域网：一次性二维码 token（5 分钟）+ TLS/自签指纹 pin 或 AES-GCM；
- 大小限制、磁盘空间检查、失败清理。
