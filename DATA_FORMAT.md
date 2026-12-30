# Android Sensor Lab V1.0 — 数据格式规范 (DATA_FORMAT)

> 所有单位、时钟域、字段语义以本文为准。会话 manifest 当前为 schema = sensorlab.session/v2、schema_version = 2；CSV/sidecar 仍为 schema_version = 1。完整契约见 [docs/DATA_CONTRACTS.md](docs/DATA_CONTRACTS.md)。
> 每个会话目录下的 `quality/schema.json` 会记录**实际写出**的 CSV 表头，可作为机器可读的字段清单。

## 1. 会话目录结构

```
<sessions-root>/S_<UTC yyyyMMdd_HHmmss_SSS>/
├── metadata.json                # 会话基本信息、设备信息、采集配置、数据策略
├── device_capabilities.json     # 采集开始时的硬件能力快照（HardwareReport）
├── timebase.json                # 会话级时间基准（见 TIMEBASE.md）
├── session_manifest.json        # 结束时的统计、行数、字节、SHA-256、完整性
├── imu/<channel>.csv            # 每个 IMU 通道一个文件
├── environment/<channel>.csv    # 每个环境传感器通道一个文件
├── gnss/
│   ├── locations.csv
│   ├── satellites.csv
│   ├── measurements.csv
│   ├── clock.csv
│   └── nmea.csv
├── camera/
│   ├── frames.csv
│   └── images/<frame>_<timestamp_ns>.jpg
├── quality/
│   ├── schema.json              # 实际 CSV 表头 + CSV 约定
│   ├── sensor_catalogue.json    # 采集时传感器通道元数据（单位/量程/采样模式）
│   ├── quality_report.json      # 质量分析结果（机器可读）
│   └── quality_report.txt       # 质量分析结果（人可读）
├── system/
│   └── events.csv               # 完整性事件（溢出/写错误/权限/异常停止）
└── algorithm/                   # 预留：算法输出目录（V1.0 为空）
```

设备上的实际根目录：`/sdcard/Android/data/com.sensorlab.android/files/sessions/`

## 2. CSV 通用约定

| 项 | 约定 |
|---|---|
| 编码 | UTF-8（无 BOM） |
| 分隔符 / 换行 | `,` / `LF` |
| 引号 | 仅当字段含逗号、双引号、换行时用双引号包裹，内部双引号双写（RFC 4180 子集） |
| 浮点格式 | Java `Double.toString()`，本地化无关，可被 Python/NumPy/MATLAB/C++ `strtod` 精确回读 |
| 非有限值 | 原样写 `NaN`、`Infinity`、`-Infinity`（便于下游统计异常值，不静默替换） |
| 时间单位 | 整数纳秒（列名以 `_ns`/`_nanos` 结尾）；毫秒列以 `_ms`/`_millis` 结尾 |
| 缺失值 | 空字符串；同时必有 `has_*` / `*_available` 布尔列说明原因 |
| 布尔值 | `true`/`false` |
| 时间列语义 | 见 TIMEBASE.md；`timestamp_ns` 为**数据源原始时间戳** |

Python 读取示例：

```python
import pandas as pd
imu = pd.read_csv("S_20261201_060512_123/imu/accel.csv")
t = imu.timestamp_ns.to_numpy()          # 原始 CLOCK_BOOTTIME 纳秒
dt = (t[1:] - t[:-1]) / 1e9              # 采样间隔（秒）
gps = pd.read_csv(".../gnss/locations.csv", keep_default_na=False)
```

## 3. IMU / 环境传感器 CSV：`imu/<channel>.csv`、`environment/<channel>.csv`

`channel` 由 **Android 标准类型**决定（与厂商无关），可能取值：

> **重要**：值列数 = 该设备上 `SensorEvent.values.length` 的真实长度，不一定等于下表的"标准"数量。
> 例如环境光传感器在部分机型（本机 STK33735）会返回 16 个通道分量（环境光 + 闪烁等厂商扩展），
> 则 `light.csv` 为 `v0..v15`（共 22 列）；`rotation_vector` 在提供 accuracy 时为 5 个值（共 11 列）。
> 下游分析必须**按表头列名读取**，不要假设固定列数。实际表头见每个会话的 `quality/schema.json`。

| channel | Android 类型 | 单位 | 值个数 | 说明 |
|---|---|---|---|---|
| `accel` | TYPE_ACCELEROMETER | m/s² | 3 | 已校准加速度（含重力） |
| `accel_uncal` | TYPE_ACCELEROMETER_UNCALIBRATED | m/s² | 3 + 3 bias | 未校准加速度 + 框架偏差估计 |
| `linear_accel` | TYPE_LINEAR_ACCELERATION | m/s² | 3 | 去重力加速度 |
| `gravity` | TYPE_GRAVITY | m/s² | 3 | 重力向量 |
| `gyro` | TYPE_GYROSCOPE | rad/s | 3 | 已校准角速度 |
| `gyro_uncal` | TYPE_GYROSCOPE_UNCALIBRATED | rad/s | 3 + 3 bias | 未校准角速度 + 偏差估计 |
| `mag` | TYPE_MAGNETIC_FIELD | µT | 3 | 已校准磁场 |
| `mag_uncal` | TYPE_MAGNETIC_FIELD_UNCALIBRATED | µT | 3 + 3 bias（硬铁偏移） | 未校准磁场 |
| `rotation_vector` | TYPE_ROTATION_VECTOR | 单位四元数 | 4 (+1 accuracy) | 系统融合姿态，四元数 (x,y,z,w) |
| `game_rotation_vector` | TYPE_GAME_ROTATION_VECTOR | 单位四元数 | 4 | 无磁力计的姿态 |
| `geomagnetic_rotation_vector` | TYPE_GEOMAGNETIC_ROTATION_VECTOR | 单位四元数 | 4 | 地磁姿态 |
| `light` | TYPE_LIGHT | lux | 1 | 环境光 |
| `proximity` | TYPE_PROXIMITY | cm | 1 | 接近（多为 on-change） |
| `pressure` | TYPE_PRESSURE | hPa | 1 | 气压计（缺失则无文件） |
| `ambient_temperature` | TYPE_AMBIENT_TEMPERATURE | °C | 1 | 环境温度 |
| `relative_humidity` | TYPE_RELATIVE_HUMIDITY | % | 1 | 相对湿度 |

表头（bias 列仅 uncalibrated 通道存在）：

```
seq,timestamp_ns,receive_nanos,session_elapsed_nanos,accuracy,v0,v1,v2[,b0,b1,b2],flags
```

| 列 | 单位 | 说明 |
|---|---|---|
| `seq` | — | 会话内全局单调递增序号（跨模态共享，用于恢复写入顺序） |
| `timestamp_ns` | ns | `SensorEvent.timestamp` 原值，CLOCK_BOOTTIME |
| `receive_nanos` | ns | 回调进入 App 的 CLOCK_BOOTTIME 时间 |
| `session_elapsed_nanos` | ns | 相对会话启动 |
| `accuracy` | — | `SensorEvent.accuracy`（0=不可靠 1=低 2=中 3=高） |
| `v0..vN` | 见上表 | 原始 `values[]`，长度 N+1 由传感器决定 |
| `b0..b2` | 同单位 | `*_UNCALIBRATED` 的 framework bias estimate（**不是芯片 ADC 原始码**） |
| `flags` | — | 预留位标志（V1.0 恒 0） |

> 注意：未校准传感器 `v0..v2` 是"未校准值"，`b0..b2` 是系统给出的偏差估计。
> 二者都不等于芯片寄存器原始值，不得称为 raw ADC。

## 4. GNSS

### 4.1 `gnss/locations.csv`

```
seq,timestamp_ns,receive_nanos,session_elapsed_nanos,provider,utc_time_millis,
elapsed_realtime_nanos_native,latitude_deg,longitude_deg,altitude_ellipsoid_m,has_altitude,
msl_altitude_m,has_msl_altitude,msl_altitude_accuracy_m,speed_mps,has_speed,bearing_deg,
has_bearing,bearing_accuracy_deg,has_bearing_accuracy,accuracy_horizontal_m,
has_horizontal_accuracy,accuracy_vertical_m,has_vertical_accuracy,speed_accuracy_mps,
has_speed_accuracy,is_mock,satellite_count,satellites_used_in_fix,ttff_millis
```

| 列 | 单位 | 说明 |
|---|---|---|
| `timestamp_ns` | ns | = `Location.elapsedRealtimeNanos`（CLOCK_BOOTTIME） |
| `utc_time_millis` | ms | `Location.time`（UTC），**非高精度** |
| `latitude_deg` / `longitude_deg` | deg | WGS-84 椭球 |
| `altitude_ellipsoid_m` | m | 椭球高 |
| `msl_altitude_m` | m | 平均海平面高（部分设备/版本提供） |
| `accuracy_horizontal_m` / `vertical_m` | m | 68% 置信半径，系统估计 |
| `satellite_count` / `satellites_used_in_fix` | 个 | 来自 extras / GnssStatus |
| `ttff_millis` | ms | 首次定位时间（若系统提供） |

> 注意：系统定位结果**不是**高精度真值，仅供实验参考。

### 4.2 `gnss/satellites.csv`（一行 = 一次状态回调中的一颗卫星）

```
seq,status_update_seq,timestamp_ns,receive_nanos,session_elapsed_nanos,constellation_type,
constellation_name,svid,cn0_dbhz,elevation_deg,elevation_available,azimuth_deg,azimuth_available,
carrier_frequency_hz,carrier_frequency_available,used_in_fix,has_ephemeris,has_almanac,
baseband_cn0_dbhz,has_baseband_cn0
```

### 4.3 `gnss/clock.csv`（`GnssClock` 原始字段）

```
seq,timestamp_ns,receive_nanos,session_elapsed_nanos,hardware_clock_discontinuity_count,
has_leap_second,leap_second,time_nanos,has_time_uncertainty_nanos,time_uncertainty_nanos,
full_bias_nanos,has_bias_nanos,bias_nanos,has_bias_uncertainty_nanos,bias_uncertainty_nanos,
has_drift_nanos_per_second,drift_nanos_per_second,has_drift_uncertainty_nanos_per_second,
drift_uncertainty_nanos_per_second,reference_carrier_frequency_hz,has_reference_carrier_frequency_hz
```

### 4.4 `gnss/measurements.csv`（每颗卫星的原始观测 + 有效性标志）

完整字段（66 列）见 `core/model/LabRecord.kt` 的 `GnssMeasurementRecord.csvHeader()`，要点：

- `received_sv_time_nanos` / `received_sv_time_uncertainty_nanos`：原始接收时刻；
- `state` 与 `state_*` 位：**原始 state 位不丢失**，同时展开成
  `state_tow_known`、`state_tow_decoded`、`state_bit_sync`、`state_subframe_sync`、
  `state_ephemeris_known`、`state_almanac_known`、`state_code_lock`、`state_msb_unknown` 等；
- `pseudorange_rate_mps` 及不确定度；
- ADR：`adr_meters` 仅在 `has_adr=true` 时存在；ADR 状态位展开为
  `adr_valid`、`adr_reset`、`adr_cycle_slip`、`adr_half_cycle_ambiguity`、`adr_multipath`；
- **`pseudorange_meters` 是派生量**：只有 STATE 位满足条件才计算，否则写 `NaN` 且
  `pseudorange_valid=false`，`pseudorange_note` 写明原因；
- GLONASS 的 `receivedSvTimeNanos` 单位为 1 ms，换算时按星座处理；
- `constellation_name`：GPS / GLONASS / BEIDOU / GALILEO / QZSS / IRNSS / SBAS / UNKNOWN(n)。

### 4.5 `gnss/nmea.csv`

```
seq,timestamp_ns,receive_nanos,session_elapsed_nanos,utc_time_millis,sentence

> 注：`sentence` 列保留原始 NMEA 语句内容，但**去除传输层 CR/LF**，
> 以保证 CSV 严格按行结构可被任意解析器（pandas / csv / MATLAB）读取。
```

## 5. `camera/frames.csv`

```
seq,receive_nanos,session_elapsed_nanos,camera_id,image_timestamp_ns,timestamp_source,
timestamp_source_known,lens_facing,hardware_level,format,width,height,file_rel_path,file_bytes,
capture_result_timestamp_ns,capture_result_timestamp_available,capture_result_matched,
exposure_time_ns,exposure_time_available,sensitivity_iso,sensitivity_available,
frame_duration_ns,frame_duration_available,rolling_shutter_skew_ns,rolling_shutter_skew_available,
ae_state,af_state,request_id
```

| 列 | 说明 |
|---|---|
| `image_timestamp_ns` | **真实采集时间戳**（`Image.getTimestamp()`），不得用保存文件时间 |
| `timestamp_source` | `REALTIME` / `UNKNOWN`（来自 `SENSOR_INFO_TIMESTAMP_SOURCE`） |
| `capture_result_matched` | CaptureResult 与图像是否配对成功 |
| `exposure_time_ns` / `sensitivity_iso` | 来自同一帧 CaptureResult，`*_available` 标明是否真实存在 |
| `file_rel_path` | 相对会话根的 JPEG 路径（`camera/images/...`） |

## 6. `system/events.csv`（完整性事件）

```
seq,timestamp_ns,receive_nanos,session_elapsed_nanos,severity,code,detail
```

| code | 含义 |
|---|---|
| `QUEUE_OVERFLOW` | 有界写队列溢出（附带累计丢弃数） |
| `WRITE_ERROR` | 写文件失败 |
| `SENSOR_REGISTER_FAILED` | 传感器/模态注册失败 |
| `PERMISSION_DENIED` | 权限被拒绝 |
| `CAMERA_ERROR` | Camera2 错误 |
| `GNSS_UNAVAILABLE` | GNSS 不可用/Provider 关闭 |
| `RECORDING_STARTED` / `RECORDING_STOPPED` | 会话生命周期 |
| `DURATION_LIMIT_REACHED` | 到达设定时长自动停止 |
| `STORAGE_LOW` | 存储空间不足 |
| `SESSION_ABNORMAL_END` | 非正常结束（如进入后台被显式停止） |

## 7. JSON 文件

### 7.1 `metadata.json`

设备信息、应用版本、采集配置、`capture_mode: "foreground_only"`、数据策略（local_only / 不上传 / 不采集标识符）。

### 7.2 `device_capabilities.json`

`HardwareReport`（与硬件审计导出 JSON 相同结构）：device / permissions / sensors[] /
package_manager_features / camera / gnss / connectivity / notes。
每个传感器条目包含 `evidence`（UNAVAILABLE | DECLARED | ENUMERATED | PERMISSION_GRANTED |
REGISTERED | DATA_RECEIVED | QUALITY_VERIFIED）。

### 7.3 `session_manifest.json`

```json
{
  "schema": "sensorlab.session/v2",
  "schema_version": 2,
  "app_version": "1.0",
  "app_version_name": "1.3.0-online",
  "session_id": "S_...",
  "label": "...",
  "start_utc_millis": 0, "stop_utc_millis": 0,
  "start_elapsed_realtime_nanos": 0, "stop_elapsed_realtime_nanos": 0,
  "duration_seconds": 0.0,
  "config": { "...": "RecordingConfig" },
  "counters": [ { "channel_key": "accel", "modality": "IMU",
                  "offered": 0, "written": 0,
                  "dropped_queue_full": 0, "write_errors": 0 } ],
  "rows_per_file": { "imu/accel.csv": 0 },
  "bytes_per_file": { "imu/accel.csv": 0 },
  "file_sha256": { "imu/accel.csv": "64 hex chars" },
  "clock_domains": ["CLOCK_BOOTTIME", "..."],
  "gnss_timebase_summary": "...",
  "camera_timestamp_sources": ["..."],
  "integrity_events": 0,
  "completed_cleanly": true,
  "notes": ["..."],
  "device": { "manufacturer": "...", "model": "..." }
}
```

- schema/schema_version：会话 manifest 主契约（v2）；旧 v1 会话继续可读。
- app_version_name：安装包真实 versionName（含 -online/-offline）；app_version 保留为历史字段。
- device：设备信息快照，便于 PC/质检在无 metadata.json 时核对数据来源。
- profile_id/profile_name/profile_schema：仅当用户选择「采集方案 / Profile」时写入；自定义配置不写，避免与实际配置不一致。

- `counters` 是**显式丢包证据**：正常情况下 `offered = written + dropped_queue_full + write_errors`；
  写入线程关闭瞬间的尾部数据可能造成差值，差值本身也是可核查的信息，不允许静默丢弃。
- `file_sha256`：科研数据完整性校验（>64 MB 文件跳过并在 notes 说明）。

### 7.4 `quality/quality_report.json`

结构见 `QualityReport.toJson()`：`channels[]`（每通道 interval 统计、非有限值、重复/逆序、
长间隔、队列丢弃、写错误、每列标量统计、静态零偏初估）、`gnss`、`camera`、
`integrity_events`、`integrity_event_codes`、`overall_notes`、`reserved_analyses`。

### 7.5 `quality/schema.json`

`{"schema_version":1,"csv_conventions":{...},"files":{"imu/accel.csv":{"header":"...","columns":[...],"bytes":123}}}`

## 8. Python 分析示例：采样率与零偏

```python
import numpy as np, pandas as pd
d = "S_20261201_060512_123"
imu = pd.read_csv(f"{d}/imu/accel.csv")
t = imu.timestamp_ns.values
print("rate Hz =", 1e9 / np.median(np.diff(t)))

xyz = imu[["v0", "v1", "v2"]].values
static = np.abs(xyz - xyz.mean(axis=0)).max(axis=1) < 0.15
if static.sum() > 100:
    print("accel static mean (含重力) =", xyz[static].mean(axis=0))

gyro = pd.read_csv(f"{d}/imu/gyro.csv")
print("gyro bias (rad/s) =", gyro[["v0","v1","v2"]].values.mean(axis=0))
```

## 9. 二期新增数据格式（V1.1）

> 全部为 App 本地文件，无网络传输；写盘目录均为 App 私有外部目录。

### 9.1 专业采集目录 pro_capture/

路径：<external-files>/pro_capture/<captureId>/

- 图像：*.png（全分辨率 YUV→ARGB→PNG 无损）或 *.dng（RAW_SENSOR via DngCreator）或 *.jpg；
- 同名 sidecar JSON（ProCaptureRecord）：相机 ID、格式、分辨率、传感器时间戳、曝光/ISO/对焦/变焦、
  流配置、文件大小与路径、能力降级说明。字段以 sensor/camera/ProCaptureModels.kt 的 toJson() 为准。

### 9.2 标定数据集（App 采集）与 calibration.json（PC 输出）

完整格式见根目录 CALIBRATION_FORMAT.md（冻结契约）。摘要：

```text
<external-files>/calibration/<datasetId>/
  capture_manifest.json    # sensorlab.calib_capture/v1（棋盘规格/相机/帧元数据/配对模式/IMU-GNSS）
  images/IMG_0001.png ...  # 全分辨率无损 PNG
  imu.csv                  # timestamp_ns,gyro_xyz,accel_xyz（行时间戳=陀螺事件；加速度列零阶保持）
  gnss.csv                 # utc_millis,lat,lon,alt,acc,速度,航向（可为空）
```

calibration.json（sensorlab.calibration/v1）：intrinsics（fx/fy/cx/cy/skew/brown_conrady 畸变/RMS/样本数）、
extrinsics.inter_camera（多摄相对 R/t + RMS + method）、extrinsics.imu_to_camera（手眼 R/t；
平移通常 translation_valid=false）、lever_arm.camera_to_gnss（公共 API 不可得则 unavailable + 需物理测量）、
images[]（每帧检测角点/棋盘位姿/RMS，供 App 独立复算 AR 投影）。

### 9.3 离线底图包 sensorlab.basemap/v1

zip 根目录 basemap.json：

```json
{"schema":"sensorlab.basemap/v1","label":"校园底图","tiles":[
  {"file":"tile_0.png","west":116.30,"south":39.95,"east":116.31,"north":39.96}
]}
```

PNG 瓦片经纬度范围为 WGS84；App 导入时校验 schema/路径/PNG 文件头，复制到 files/basemaps/<id>/。

### 9.4 多摄并发审计 JSON multi_camera_audit.json

由硬件审计 → 多摄并发页导出（SAF）：app_visible_camera_ids、cameras[]（面向/硬件级别/物理相机 ID/能力/
最大分辨率）、concurrent_sets_declared[]、concurrent_open_attempts[]（opened/failures/elapsed_ms）、
per_session_limits[]（格式/最大分辨率/minFrameDuration/上界 FPS/高速配置）、rear_camera_count、
three_rear_concurrent_possible（true/false/null=证据不足）、verdict、evidence[]、notes[]。

### 连续视频采集

录制页默认选择连续 MP4。旧预设和定时 JPEG 模式继续使用原有帧表。连续视频模式只记录图像，通过 Camera2 和设备编码器保存为 H.264，不申请麦克风权限。

- `camera/video.mp4` 是已封存并通过视频轨道读取检查的文件。未封存的视频保留为 `camera/video.partial.mp4`，会话标记为未完整保存。
- `camera/video_capture.csv` 记录 Camera2 帧号、传感器曝光时间戳、回调到达的 BOOTTIME、曝光时长与 ISO。空字段表示设备未提供该值。会话备注记录相机时间戳域。
- MP4 的呈现时间戳和曝光表是两条独立时间序列。当前没有逐帧关联，不能用表格行号或视频帧率把抽帧结果直接与 IMU 对齐。EXIF 方向、相机标定与专业采集仍按各自工具的契约处理。
- 视频画面采用设备提供的最高 720p 或以下的配置，当前录制页不显示视频实时预览；其他通道可继续监看。

电脑安装 FFmpeg 后，可按帧数或最小时间间隔抽帧：

```sh
python3 tools/extract_video_frames.py session/camera/video.mp4 frames --every-nth 15
python3 tools/extract_video_frames.py session/camera/video.mp4 frames-by-time --interval 0.5
```

输出包含 PNG 和 `frames.csv`，每行的 `video_pts × time_base_num / time_base_den` 是该帧在原视频时间轴上的秒数。图片保留编码像素方向，便于后处理统一应用旋转及相机内参；抽帧仅生成新文件。
