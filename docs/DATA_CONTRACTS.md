# SensorLab 共享数据契约（P0）

> 适用：Android App、PC 客户端、质检/分析脚本、云端数据导入。
> 原则：字段只增不删；major 版本不兼容；路径用相对路径；完整性用 SHA-256；
> 每个契约都有唯一 schema 字符串和版本号。

---

## 1. 会话数据：session_manifest.json

schema 为 sensorlab.session/v2，schema_version = 2。

~~~json
{
  "schema": "sensorlab.session/v2",
  "schema_version": 2,
  "app_version": "1.0",
  "app_version_name": "1.3.0-online",
  "session_id": "S_20261204_101500_123",
  "label": "gnss_ins_quick",
  "start_utc_millis": 0,
  "stop_utc_millis": 0,
  "start_elapsed_realtime_nanos": 0,
  "stop_elapsed_realtime_nanos": 0,
  "duration_seconds": 30.0,
  "config": {},
  "counters": [],
  "rows_per_file": {},
  "bytes_per_file": {},
  "file_sha256": {},
  "clock_domains": [],
  "gnss_timebase_summary": null,
  "camera_timestamp_sources": [],
  "integrity_events": 0,
  "completed_cleanly": true,
  "notes": [],
  "device": {},
  "profile_id": "quick_imu",
  "profile_name": "IMU 快速采集",
  "profile_schema": "sensorlab.profile/v1"
}
~~~

兼容规则：

- 旧 v1 会话（没有 schema，或 schema_version=1）继续可读；
- 新代码只认 v1/v2；v3+ 拒绝并提示升级；
- manifest 的 schema_version 与 CSV/sidecar 的 schema_version=1 是两套版本，不要混用；
- profile_id / profile_name / profile_schema 仅在用户选择采集方案时出现；自定义配置不写这三项；
- PC 读取时同时兼容嵌套 profile 对象与顶层 profile_id 平铺字段。

实现：

- Android 常量与解析：app/src/main/java/com/sensorlab/android/core/model/SessionContract.kt
- Android 写入：core/model/SessionModels.kt + recorder/RecordingEngine.kt
- PC 导入识别：pc/app/projects.py（detect_dataset）

---

## 2. 采集 Profile：sensorlab.profile/v1

配置文件位于 Android assets/profiles/，用于描述一次采集的传感器组合与参数。

~~~json
{
  "schema": "sensorlab.profile/v1",
  "id": "quick_imu",
  "name": "IMU 快速采集",
  "description": "accel/gyro/rotation_vector 200 Hz，30 秒",
  "duration_s": 30,
  "sources": [
    {"type": "imu", "sensors": ["accel", "gyro", "rotation_vector"], "rate_hz": 200}
  ],
  "post": [{"type": "quality", "report": true}]
}
~~~

- 必需：schema/id/name/sources；duration_s 缺省表示不限时；
- source type：imu/environment/gnss/camera；
- 未知顶层字段忽略（前向兼容），未知 source type 报错；
- 解析器：Android core/recording/RecordingProfile.kt（返回显式 Success/Failure，不抛异常）。

---

## 3. 导入回执：import_receipt.json

由 PC 端在数据集进入项目库时写入，schema 为 sensorlab.import_receipt/v1：

~~~json
{
  "schema": "sensorlab.import_receipt/v1",
  "dataset_id": "S_20261204_101500_123",
  "kind": "session",
  "source": "zip:session.zip",
  "source_hash": "sha256-of-zip",
  "imported_at": "2026-12-04T02:15:00Z",
  "file_count": 38,
  "total_bytes": 9894571,
  "manifest_schema": "sensorlab.session/v2",
  "files": [{"path": "imu/accel.csv", "size": 123, "sha256": "..."}],
  "notes": ""
}
~~~

实现：pc/app/projects.py + transfer.import_zip/import_remote；读取：pc/app/io/sources.read_receipt。

---

## 4. 处理运行：run.json

由 PC plugin 在处理完成后写入，schema 为 sensorlab.run/v1：

~~~json
{
  "schema": "sensorlab.run/v1",
  "run_id": "20261204T021315Z_17fd474a",
  "plugin_id": "quality.report",
  "plugin_name": "质量报告",
  "plugin_version": "0.2.0",
  "status": "succeeded",
  "created_at": "2026-12-04T02:13:15Z",
  "started_at": "2026-12-04T02:13:15Z",
  "finished_at": "2026-12-04T02:13:15Z",
  "duration_s": 0.1,
  "params": {},
  "input": {"dataset_id": "S_20261204_101500_123", "kind": "session", "source_hash": "..."},
  "outputs": [{"path": "outputs/report.json", "size": 12, "sha256": "..."}],
  "tool_versions": {"sensorlab_pc": "0.1", "python": "3.11.17", "platform": "win32"},
  "error": ""
}
~~~

- run 目录：<project>/runs/<run_id>/，输出放 outputs/；
- 输出路径相对 run 目录，不允许绝对路径/..；
- 记录输入哈希 + 参数 + 工具版本，保证可复现；
- 实现：pc/app/workspace/runs.py，配合 pc/app/core/tasks.py。

---

## 5. PC 质量摘要：quality_summary.json

PC 内置插件 builtin.quality 的产物，schema 为 sensorlab.quality_summary/v1：

~~~json
{
  "schema": "sensorlab.quality_summary/v1",
  "generated_at": "2026-12-04T03:08:52Z",
  "dataset": {"dataset_id": "S_...", "kind": "session", "source": "zip:...", "source_hash": "...", "root": "S_..."},
  "manifest_schema": "sensorlab.session/v2",
  "profile": {"id": "quick_imu", "name": "IMU 快速采集", "schema": "sensorlab.profile/v1"},
  "files": {"count": 4, "bytes": 216},
  "streams": [{"path": "imu/accel.csv", "size": 28, "rows": 2, "columns": ["t","x","y","z"], "truncated": false, "error": ""}],
  "limits": {"row_limit": 100000, "max_row_limit": 5000000},
  "plugin": {"plugin_id": "builtin.quality", "name": "质量摘要", "version": "1.0.0"},
  "tool_versions": {"python": "3.11.17", "platform": "windows"}
}
~~~

- 只做文件/行数摘要，不复制 Android 质量算法；
- CSV 行数受 row_limit 限制，超过时 truncated=true；
- 输出位于 runs/<run_id>/outputs/quality_summary.json，并登记进 run.json。

## 6. 版本与兼容检查清单

- 新字段只能追加；删除/改语义必须升 major schema；
- 客户端读到更高 major：拒绝并提示升级；
- 服务端/PC 新增字段：读端忽略未知字段；
- 每次发布：跑一遍真实会话导入 + 质检 + 报告生成；
- 哈希算法统一 SHA-256，编码统一 UTF-8，时间统一 UTC ISO8601；
- 不允许把本机绝对路径、密码、token 写入 manifest/run.json。
