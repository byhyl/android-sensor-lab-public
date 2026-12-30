# Android Sensor Lab V1.0 — 时间基准与时间戳规范 (TIMEBASE)

> 本文件是 V1.0 时间戳处理的**唯一权威说明**。所有 CSV/JSON 字段的时钟域以本文为准。
> 设计原则：**保留原始时钟字段，绝不改写、绝不用回调到达时间替代采样时间、绝不假设未声明的时钟对齐。**

## 1. 为什么时间戳是本项目的第一优先级

多传感器融合（GNSS/INS、VIO）、摄影测量、Allan 方差、六位置标定等科研任务，全部以
"不同模态的样本在**同一时间轴**上可比较"为前提。手机上的时间戳来自多个时钟域，且
不同厂商对同一 API 的实现差异很大。本项目因此：

1. 每个样本同时保留**原始时间戳 + 时钟域标识 + 回调接收时刻**；
2. 会话级记录**时间基准快照**（`timebase.json`）；
3. 只在**诊断**中使用跨时钟换算，绝不回写到原始数据；
4. 在文档和 UI 中显式声明每一个时钟域的语义与不确定度。

## 2. 使用的时钟域

| 时钟域 ID | 来源 API | 语义 | 是否含休眠 | 是否可跳变 |
|---|---|---|---|---|
| `CLOCK_BOOTTIME` | `SensorEvent.timestamp`、`Location.elapsedRealtimeNanos`、`SystemClock.elapsedRealtimeNanos()` | 开机以来单调纳秒时间 | 是 | 否（只有重启归零） |
| `CLOCK_MONOTONIC` | `System.nanoTime()` | 开机以来单调纳秒时间 | **否**（深度休眠期间暂停） | 否 |
| `CLOCK_REALTIME` | `System.currentTimeMillis()` | 墙上时间 | 是 | **是**（NTP/用户改时间） |
| `GNSS_TIME` | `GnssClock.timeNanos`/`fullBiasNanos`/`biasNanos` | GNSS 系统时间（GPS/GLONASS/BDS…） | 不适用 | 由 `hardwareClockDiscontinuityCount` 检测 |
| `CAMERA_SENSOR_TIMESTAMP` | `Image.getTimestamp()`、`CaptureResult.SENSOR_TIMESTAMP` | Camera2 图像曝光时间戳，**单位与域依赖 `SENSOR_INFO_TIMESTAMP_SOURCE`** | 取决于来源 | 取决于来源 |
| `UTC` | `Location.time`、NMEA、`System.currentTimeMillis()` | 民用协调世界时（毫秒） | 是 | 是 |
| `UNKNOWN` | 来源未定义 | **禁止**假设与其他时钟对齐 | — | — |

### 2.1 关键结论

- `SensorEvent.timestamp` 与 `SystemClock.elapsedRealtimeNanos()` 同域（CLOCK_BOOTTIME），
  因此 IMU 样本之间、IMU 与环境传感器之间、IMU 与 `Location.elapsedRealtimeNanos` 之间**可以直接比较**。
- `Location.getTime()`（UTC 毫秒）**不能**用作高精度比较：其分辨率与来源由系统决定。
- Camera2 的 `SENSOR_TIMESTAMP`：
  - `SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME` → 与 CLOCK_BOOTTIME 同域，可与 IMU 直接比较；
  - `SENSOR_INFO_TIMESTAMP_SOURCE == UNKNOWN` → **时钟域未定义**，不得假设与 IMU 对齐。
    本项目在 `camera/frames.csv` 的 `timestamp_source`/`timestamp_source_known` 列、
    以及 `timebase.json` 的 notes 中显式记录该事实。
- GNSS 原始时钟（`GnssClock`）需要根据 `fullBiasNanos`/`biasNanos`/`leapSecond` 换算，
  且包含未知的回调延迟；本项目只做**诊断性**偏移估计（见第 5 节）。

## 3. 每个样本保留的时间字段

### 3.1 传感器样本（`imu/*.csv`、`environment/*.csv`）

| 列 | 含义 | 时钟域 |
|---|---|---|
| `timestamp_ns` | `SensorEvent.timestamp` 原值（未做任何修改） | CLOCK_BOOTTIME |
| `receive_nanos` | 回调进入 App 时的 `SystemClock.elapsedRealtimeNanos()` | CLOCK_BOOTTIME |
| `session_elapsed_nanos` | `receive_nanos - 会话启动 elapsedRealtimeNanos` | 会话相对时间 |

- `receive_nanos - timestamp_ns` = **框架 + 调度回调延迟**，可用于诊断毛刺，但**不能**替代 `timestamp_ns`。
- 无硬件序号：`receive` 与 `timestamp` 的差值分布可提示阻塞，但**无法**精确区分底层丢包与应用层丢弃
  （见 `quality/quality_report.json` 的 `suspected sampling gap` 说明）。

### 3.2 GNSS

| 文件 | 时间列 | 时钟域/说明 |
|---|---|---|
| `gnss/locations.csv` | `timestamp_ns` = `Location.elapsedRealtimeNanos`；`utc_time_millis` = `Location.time`；另有 `receive_nanos`、`session_elapsed_nanos` | BOOTTIME + UTC |
| `gnss/satellites.csv` | `timestamp_ns` = `status_update_nanos`（GnssStatus 回调时的 elapsedRealtimeNanos） | BOOTTIME |
| `gnss/clock.csv` | `timestamp_ns` = `receive_nanos`；原始 GNSS 时钟在 `time_nanos`/`full_bias_nanos`/`bias_nanos`/`leap_second`/… | GNSS_TIME（原始）+ BOOTTIME（接收） |
| `gnss/measurements.csv` | `received_sv_time_nanos`、`time_offset_nanos`、`full_bias_nanos`（来自时钟快照） | GNSS_TIME |
| `gnss/nmea.csv` | `utc_time_millis`（框架回调时间）+ `receive_nanos` + 原始语句 | UTC + BOOTTIME |
| `camera/frames.csv` | `image_timestamp_ns`（`Image.getTimestamp()`）、`capture_result_timestamp_ns`（`SENSOR_TIMESTAMP`）、`receive_nanos`、`session_elapsed_nanos` | CAMERA + BOOTTIME |

## 4. `timebase.json`（会话级时间基准快照）

会话启动瞬间一次性采集，之后**不再修改**：

```json
{
  "schema_version": 1,
  "session_id": "S_20261201_060512_123",
  "start_utc_millis": 1796105112123,
  "start_utc_iso": "2026-12-01T06:05:12.123Z",
  "start_elapsed_realtime_nanos": 1234567890123,
  "start_nano_time": 987654321000,
  "utc_read_elapsed_realtime_nanos": 1234567890100,
  "utc_read_uncertainty_nanos": 46,
  "boot_clock_resolution_nanos": 1,
  "time_zone_id": "Asia/Shanghai",
  "time_zone_offset_millis": 28800000,
  "clock_domains": { "...": "各字段所属时钟域说明" },
  "clock_offsets": [ { "from_domain": "GNSS_TIME", "to_domain": "CLOCK_BOOTTIME", "...": "诊断用" } ],
  "notes": [ "会话启动时刻同时读取 CLOCK_BOOTTIME 与 UTC；两者读取间隔即 UTC 映射不确定度。", "..." ]
}
```

字段说明：

- `start_utc_millis`：调用 `System.currentTimeMillis()` 得到的 UTC 毫秒；
- `start_elapsed_realtime_nanos`：紧随其后的 `SystemClock.elapsedRealtimeNanos()`，
  **作为会话的相对时间零点**（所有 `session_elapsed_nanos` 都以它为基准）；
- `utc_read_elapsed_realtime_nanos`：UTC 读取时刻（取两次 BOOTTIME 读取的中点）；
- `utc_read_uncertainty_nanos` = |t1 − t0|，即 UTC 与 BOOTTIME 两次读取之间的间隔，
  是 UTC 映射的**下界不确定度**（未包含系统 UTC 自身误差与晶振漂移）；
- `start_nano_time`：`System.nanoTime()`，仅用于与 CLOCK_MONOTONIC 对照（不含休眠）。

### 4.1 UTC 映射（仅用于显示与粗对齐）

```
utc_ms(boottime_ns) ≈ start_utc_millis + (boottime_ns − utc_read_elapsed_realtime_nanos) / 1e6
```

该公式假设 BOOTTIME 与 UTC 速率恒定、期间 UTC 未被调整。实现见
`TimebaseSnapshot.boottimeToUtcMillis()`。**不得用于产生"真值"**；高精度对齐需要外部授时或 PPS 参考。

## 5. GNSS 时间域换算与诊断

`GnssClock` 关键字段：

- `timeNanos`：接收机硬件时钟计数（ns）；
- `fullBiasNanos`：接收机时钟与 GPS 时间（自 1980‑01‑06）之差（ns）；
- `biasNanos`：亚纳秒级偏差修正；
- `timeUncertaintyNanos` / `biasUncertaintyNanos`：不确定度；
- `leapSecond`：闰秒数（GPS−UTC）；
- `hardwareClockDiscontinuityCount`：硬件时钟不连续计数（变化即说明时钟被重置/跳变）。

计算（`TimebaseMath`）：

```
gnss_time_since_epoch_ns = timeNanos − fullBiasNanos − (hasBias ? biasNanos : 0)
gnss_utc_millis = GPS_EPOCH_TO_UNIX_MILLIS + gnss_time_since_epoch_ns / 1e6 − leapSecond * 1000
GPS_EPOCH_TO_UNIX_MILLIS = 315964800000
```

- `fullBiasNanos == 0`（首次定位前常见）→ **判定为无效**，返回 `null`，不做换算，不写 0。
- GNSS→BOOTTIME 偏移估计：
  `offset = receive_elapsedRealtime_ns − gnss_utc_millis*1e6`
  该值**包含未知回调延迟**，因此是不确定度为 ∞ 的**诊断量**，只写入诊断字段，
  **不参与任何时间戳换算**。实现见 `TimebaseMath.gnssToBoottimeOffsetNanos()`。
- `hardwareClockDiscontinuityCount` 变化会在质量报告中统计为 `clock_discontinuities`。

## 6. Camera2 时间戳规范

- 帧时间戳一律取 `Image.getTimestamp()`（内部即 `SENSOR_TIMESTAMP`），
  **绝不使用** `System.currentTimeMillis()` 或保存文件的时间。
- 每帧同时保存 `capture_result_timestamp_ns`（`CaptureResult.SENSOR_TIMESTAMP`）与
  `capture_result_matched`（是否与图像帧配对成功）。
- 曝光元数据（`SENSOR_EXPOSURE_TIME`、`SENSOR_SENSITIVITY`、`SENSOR_FRAME_DURATION`、
  `SENSOR_ROLLING_SHUTTER_SKEW`）来自同一 CaptureResult，并带 `*_available` 标志。
- `timestamp_source` 记录 `REALTIME`/`UNKNOWN`；`UNKNOWN` 时质量报告与 UI 都明确提示
  "不得假设与 IMU 对齐"。
- 请求串行化：同一时刻只允许一个 still 请求在飞，用 requestId 队列把 CaptureResult 与 Image 配对，
  **不允许**"猜"元数据。

## 7. 会话内的统一参考时间

- **所有可比较模态统一以 CLOCK_BOOTTIME 为参考**（`timestamp_ns` / `receive_nanos`）。
- 会话相对时间 `session_elapsed_nanos = receive_nanos − start_elapsed_realtime_nanos`。
- 跨模态对齐建议（供后续算法使用，V1.0 不实现插值）：
  1. 若相机 `timestamp_source == REALTIME`，可直接与 IMU 时间戳做差；
  2. GNSS 位置用 `Location.elapsedRealtimeNanos`（BOOTTIME）对齐；
  3. GNSS 原始观测用 `gnss/clock.csv` 自行重建接收机时钟模型，**不要**直接使用 `receive_nanos`；
  4. 相机为 `UNKNOWN` 时，只能通过曝光时刻估计+标定（如 LED/时间同步板）获得偏移，V1.0 明确标记
     `NOT SYNCHRONIZED`。

## 8. 严禁事项（代码与评审检查项）

1. ❌ 用 `receive_nanos` 或回调到达时间替代 `SensorEvent.timestamp`；
2. ❌ 在导出数据时"修正"原始时间戳或插值补点；
3. ❌ 在 `timestamp_source == UNKNOWN` 时声称相机与 IMU 已同步；
4. ❌ 将 `fullBiasNanos == 0` 的 GNSS 时钟参与换算；
5. ❌ 把未校准传感器的偏差估计当作芯片 ADC 原始值；
6. ❌ 把 `Location` 结果当作高精度真值。

## 9. 相关实现文件

| 文件 | 作用 |
|---|---|
| `core/time/Clock.kt` | 唯一读取系统时钟的入口（可注入假时钟，便于单元测试） |
| `core/time/Timebase.kt` | `TimebaseSnapshot`、`TimebaseManager`、`TimebaseMath` |
| `core/model/LabRecord.kt` | 各数据记录的时钟域字段 |
| `recorder/RecordingEngine.kt` | 会话启动时写 `timebase.json` |
| `sensor/imu/ImuRecordingSource.kt` | `SensorEvent.timestamp` 原样落盘 |
| `sensor/gnss/GnssMeasurementParser.kt` | GNSS 时钟/测量解析与有效性判断 |
| `sensor/camera/CameraController.kt` | Camera2 帧时间戳与 CaptureResult 配对 |
| `quality/QualityAnalyzer.kt` | 时钟域统计、重复/逆序/长间隔诊断 |
