# 局域网传输协议（B 通道，MVP v1）

> 目标：同一 Wi-Fi 下，Android Online 版把会话/标定数据通过手机本地 HTTP 服务传给 PC；
> PC 下载 ZIP 后复用现有 import_zip 入库。当前为 MVP：一次性 token、整包下载，暂不做
> 断点续传与 TLS；后续版本再升级到分块/签名。

## 1. 拓扑

~~~text
PC (LanClient)  --HTTP/1.1 + X-SensorLab-Token-->  Android Online (LanTransferService)
      |                                                      |
      +-- 下载 {dataset_id}.zip -> ProjectStore.import_zip --+
~~~

- Android 在局域网内监听 0.0.0.0，默认端口 8787（可由实现选择，但 UI 必须显示实际值）；
- PC 输入手机显示的 IP、端口和 6 位访问码；
- 只允许局域网访问；服务启动时随机生成访问码，停止/退出即失效。

## 2. 鉴权

除 /api/info 外的接口必须携带请求头：

~~~http
X-SensorLab-Token: 123456
~~~

- 缺失/错误：HTTP 401 + JSON {"error":"unauthorized"}；
- token 由手机服务生成并显示在 App 页面；PC 每次请求携带；
- MVP 不做 TLS；不要在不可信公共 Wi-Fi 使用。

## 3. 接口

### GET /api/info

无需鉴权，返回服务与设备信息：

~~~json
{
  "schema": "sensorlab.lan/v1",
  "device": "DemoPhone",
  "app_version": "1.3.0-online",
  "port": 8787,
  "platform": "android"
}
~~~

### GET /api/datasets

返回可下载数据集列表：

~~~json
{
  "schema": "sensorlab.lan/v1",
  "datasets": [
    {
      "id": "S_20261204_101500_123",
      "kind": "session",
      "bytes": 9894571,
      "files": 38,
      "modified": "2026-12-04T02:15:00Z"
    },
    {
      "id": "DS_20200101_120001",
      "kind": "calibration",
      "bytes": 123456789,
      "files": 210,
      "modified": "2020-01-01T12:00:01Z"
    }
  ]
}
~~~

- kind：session | calibration；
- id 必须是 App 的目录名，不含 /、..；
- 列表只包含 sessions/ 与 calibration/ 下合法数据集。

### GET /api/datasets/{id}.zip

下载单个数据集，Content-Type: application/zip；ZIP 内条目相对数据集根目录，
或统一带一层 {id}/ 前缀（PC import_zip 两者都兼容）。建议带 {id}/ 前缀。

- id 必须来自列表接口；路径白名单，禁止 ../、绝对路径、符号链接逃逸；
- 数据集不存在：404 JSON {"error":"dataset_not_found"}；
- 文件过大/空间不足：500 JSON {"error":"..."}；
- 不支持 range（MVP 不做断点续传）。

## 4. 错误格式

~~~json
{"error": "unauthorized"}
{"error": "dataset_not_found"}
{"error": "internal_error"}
~~~

HTTP 状态：200/400/401/404/500。

## 5. PC 导入流程

1. LanClient.info() 校验 schema=sensorlab.lan/v1；
2. LanClient.list() 展示数据集；
3. 下载 {id}.zip 到项目临时目录（staging，非最终 datasets/）；
4. 复用 transfer.import_zip：校验路径穿越、识别 session/calibration、写 import_receipt；
5. 成功后删除临时 zip（可配置保留）；
6. 失败清理 staging，UI 显示可读错误。

## 6. 安全与已知限制

- 一次性 6 位 token；同一 Wi-Fi 内可见，禁止公网/公共 Wi-Fi 使用；
- 仅 GET；不提供任意文件下载，只允许白名单数据集目录；
- 服务停止/App 退出 token 失效；
- MVP 明文 HTTP，无 TLS；PC 端不校验证书；
- 大文件传输失败需重试；断点/签名/chunk 留待 v2。

## 7. 协议版本

schema = sensorlab.lan/v1；不兼容变更升 v2，PC 侧拒绝未知 major。
