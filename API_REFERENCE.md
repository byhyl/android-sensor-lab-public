# API 参考 (API_REFERENCE)

> 面向二次开发：列出 V1.0 的公共接口、数据契约与扩展点。所有接口均为本工程源码内的 Kotlin 声明，
> 包名前缀 `com.sensorlab.android`。签名以源码为准（本文档与源码同步维护）。

---

## 1. core/model — 统一数据模型

### 1.1 枚举

| 声明 | 取值 | 用途 |
|---|---|---|
| `Modality` | `IMU / ENVIRONMENT / GNSS / CAMERA / SYSTEM`（含 `dir` 子目录名、`labelZh`） | 会话目录与统计分组 |
| `ClockDomain` | `BOOTTIME / MONOTONIC / REALTIME / GNSS / CAMERA / UTC / UNKNOWN` | 每个时间戳的时钟域 |
| `CapabilityEvidence` | `UNAVAILABLE(0) < DECLARED(1) < ENUMERATED(2) < PERMISSION_GRANTED(3) < REGISTERED(4) < DATA_RECEIVED(5) < QUALITY_VERIFIED(6)` | 能力声明的证据等级 |
| `EventSeverity` | `INFO / WARN / ERROR / FATAL` | 完整性事件级别 |
| `RecordingState` | `IDLE / PREPARING / RECORDING / STOPPING / COMPLETED / ERROR` | 会话状态 |
| `EventCode` | `QUEUE_OVERFLOW、WRITE_ERROR、SENSOR_REGISTER_FAILED、PERMISSION_DENIED、CAMERA_ERROR、GNSS_UNAVAILABLE、RECORDING_STARTED/STOPPED、DURATION_LIMIT_REACHED、STORAGE_LOW、SESSION_ABNORMAL_END` | system/events.csv 事件码 |

### 1.2 记录契约

```kotlin
interface LabRecord {
    val seq: Long                  // 会话内全局单调序号
    val modality: Modality
    val channelKey: String         // 稳定通道 ID（如 accel、image）
    val timestampNanos: Long       // 数据源原始时间戳（绝不改写）
    val clockDomain: ClockDomain
    val receiveNanos: Long         // 回调进入 App 的 CLOCK_BOOTTIME
    val sessionElapsedNanos: Long  // receiveNanos - 会话起点
    val relPath: String            // 相对会话根的落盘路径
    fun csvHeader(): String
    fun csvRow(): String
}
```

实现类（均位于 `core/model/LabRecord.kt`）：

| 类 | 落盘路径 | 说明 |
|---|---|---|
| `SensorSample` | `imu/<channel>.csv`、`environment/<channel>.csv` | `values`（原始值，未校准通道为 3 轴）+ `biasEstimate`（框架偏差）+ `accuracy` + `flags` |
| `GnssLocationRecord` | `gnss/locations.csv` | 定位解，所有可选字段带 `has*` 标志 |
| `GnssSatelliteRecord` | `gnss/satellites.csv` | 一行=一次状态回调中的一颗卫星 |
| `GnssClockRecord` | `gnss/clock.csv` | GnssClock 原始字段 |
| `GnssMeasurementRecord` | `gnss/measurements.csv` | 原始观测 + state/ADR 位 + 派生伪距有效性 |
| `GnssNmeaRecord` | `gnss/nmea.csv` | 原始语句（落盘前去 CR/LF） |
| `CameraFrameRecord` | `camera/frames.csv` | 真实帧时间戳 + 曝光元数据 + 文件路径 |
| `EventRecord` | `system/events.csv` | 完整性事件 |

### 1.3 会话上下文与配置

```kotlin
class Sequencer { fun next(): Long; fun current(): Long }
data class RecordingContext(
    val sessionId: String,
    val sessionStartElapsedRealtimeNanos: Long,
    val sequencer: Sequencer,
) { fun receiveNanosNow(): Long; fun elapsedNanos(receiveNanos: Long): Long }

data class RecordingConfig(
    label, imuChannels: List<String>, imuRequestedRateHz: Int, imuMaxReportLatencyUs: Int,
    environmentChannels: List<String>, environmentRequestedRateHz: Int,
    enableGnss: Boolean, gnssMinIntervalMs: Long, gnssMinDistanceMeters: Float,
    enableGnssMeasurements: Boolean, enableNmea: Boolean,
    enableCamera: Boolean, cameraId: String?, cameraCaptureWidth/Height: Int,
    cameraJpegPeriodMs: Long, cameraFormat: String,
    maxDurationSec: Int?, keepScreenOn: Boolean,
) { fun toJson(): JsonValue; companion object { fun fromJson(v: JsonValue): RecordingConfig } }
```

### 1.4 报告模型

| 类型 | 用途 |
|---|---|
| `HardwareReport` / `SensorProbeReport` / `SensorDescriptor` / `DeviceInfo` / `PermissionStatus` / `CameraAuditReport` / `CameraDeviceAudit` / `GnssAuditReport` / `ConnectivityAudit` | 硬件审计与 `device_capabilities.json` |
| `SessionManifest` / `SessionSummary` / `ChannelCounters` / `RecordingStatus` | 会话 manifest、浏览、实时状态 |
| `QualityReport` / `ChannelQuality` / `GnssQuality` / `CameraQuality` / `Cn0Stats` | 质量分析结果 |
| 均提供 `toJson(): JsonValue` | 可直接写入 JSON 文件 |

## 2. core/time — 时间基准

```kotlin
interface MonotonicClock { fun elapsedRealtimeNanos(): Long; fun nanoTime(): Long; fun currentTimeMillis(): Long }
object AndroidClock : MonotonicClock          // 唯一读取系统时钟的入口（可注入假时钟做单测）

class TimebaseManager(clock: MonotonicClock = AndroidClock) {
    fun captureSessionStart(sessionId: String): TimebaseSnapshot
    fun nowElapsedRealtimeNanos(): Long
}

data class TimebaseSnapshot(..., startUtcMillis, startElapsedRealtimeNanos, startNanoTime,
    utcReadElapsedRealtimeNanos, utcReadUncertaintyNanos, ...) {
    fun sessionElapsedNanos(boottimeNanos: Long): Long
    fun boottimeToUtcMillis(boottimeNanos: Long): Double    // 显示/粗对齐专用
    fun toJson(): JsonValue
}

object TimebaseMath {   // 纯函数，JVM 可单测
    fun gnssTimeSinceEpochNanos(...): Double
    fun gnssUtcMillis(...): Double?                          // fullBiasNanos=0 → null（不伪造）
    fun gnssToBoottimeOffsetNanos(...): ClockOffsetRecord     // 仅诊断，不用于改写时间戳
    fun cameraTimestampDiagnostic(...): Pair<Boolean, String>
}
```

## 3. core/capability — 能力探测

```kotlin
object SensorCatalog {
    fun enumerate(context: Context): List<SensorDescriptor>
    fun describe(sensor: Sensor): SensorDescriptor
    fun findSensor(context: Context, channelKey: String): Sensor?
    fun channelKeyFor(sensor: Sensor): String     // 由 Android 标准 type 决定
    fun valueCountForType(type: Int): Int
    fun unitForType(type: Int): String
    fun typeName(type: Int): String
    fun isImuType(type: Int): Boolean
    fun isEnvironmentType(type: Int): Boolean
    fun reportingModeName(mode: Int): String
    fun maxDeclaredRateHz(descriptors: List<SensorDescriptor>): Double?
}

object Permissions {
    const val HIGH_RATE_THRESHOLD_HZ = 200
    fun snapshot(context: Context): PermissionStatus
    fun hasCamera(context): Boolean; fun hasFineLocation(context): Boolean
    fun hasHighSamplingRate(context): Boolean
    fun highRateNote(context: Context, requestedRateHz: Int): String?
}

object DeviceInfoProvider { fun collect(context): DeviceInfo; fun featureSnapshot(context): Map<String, Boolean> }
```

## 4. core/storage — 会话存储与导出

```kotlin
object SessionStorage {
    const val SCHEMA_VERSION = 1
    fun rootDir(context: Context): File                     // <app external files>/sessions
    fun newSessionId(utcMillis: Long = ...): String         // S_yyyyMMdd_HHmmss_SSS (UTC)
    fun createSessionDirectory(context, sessionId): File    // 自动创建全部子目录
    fun listSessionDirs(context): List<File>
    fun writeText(file: File, content: String)              // 原子写（tmp + rename）
    fun sha256(file: File): String
}

object SessionRepository {
    fun listSessions(context): List<SessionSummary>
    fun summarise(dir: File): SessionSummary?
    fun deleteSession(context, sessionDir: File): Boolean    // 仅限 sessions 根内
    fun loadJson(sessionDir: File, relPath: String): JsonValue?
    fun listFiles(sessionDir: File): List<SessionFileEntry>
}

object SessionExporter {
    data class ExportResult(val success: Boolean, val entries: Int, val bytes: Long, val message: String?)
    fun exportToUri(context: Context, sessionDir: File, target: Uri): ExportResult   // SAF ZIP
}
```

## 5. recorder — 采集编排

```kotlin
class RecordingEngine(appContext: Context) {
    val status: StateFlow<RecordingStatus>
    fun start(requested: RecordingConfig): StartOutcome
    fun stop(): StopOutcome
    fun stopForForegroundLoss()          // 进入后台时显式停止（V1.0 前台采集契约）
    fun isRecording(): Boolean
    fun currentSessionDir(): File?
    fun countersSnapshot(): List<ChannelCounters>
    fun shutdown()
}

interface RecordingSource {
    val modality: Modality
    val displayName: String
    fun start(context: RecordingContext, sink: (LabRecord) -> Unit,
              eventSink: (severity: String, code: String, detail: String) -> Unit): SourceStartResult
    fun stop(): SourceStopResult
}

class SessionWriter(sessionDir: File, capacity: Int = 60000) {
    fun start(); fun offer(record: LabRecord): Boolean
    fun queueDepth(): Int; fun queueCapacity(): Int
    fun counterSnapshot(): List<ChannelCounters>
    fun close(): WriterCloseResult       // drain → flush → 行数/字节/SHA-256
}

object StorageMonitor { fun snapshot(context): StorageSnapshot; const val RESERVE_BYTES = 256 MB }
```

各模态实现：`ImuRecordingSource`、`EnvironmentRecordingSource`、`GnssRecordingSource`、`CameraRecordingSource`
（构造参数接收 `RecordingConfig` 的对应字段；未传时按默认配置并在 `notes` 说明）。

## 6. sensor/imu 与 sensor/environment

```kotlin
class ImuLabController(context: Context) {
    fun availableChannels(): List<ChannelState>
    fun start(selectedChannels: List<String>, requestedRateHz: Int, sink: ((SensorSample) -> Unit)? = null): String?
    fun stop()
    fun snapshot(): LiveState                      // 不可变快照：值/偏差/精度/观测频率/姿态
    fun chartBuffer(channelKey: String, axis: Int): ChartBuffer?
    fun chartSeries(channelKey: String, maxPoints: Int = 240): List<ChartSeries>
}

object AttitudeMath {   // 四元数/欧拉角(Z-Y-X)/旋转矩阵/重力方向，纯函数
    fun fromRotationVector(values: DoubleArray): Quaternion?
    fun toEuler(q: Quaternion): EulerAngles
    fun toRotationMatrix(q: Quaternion): DoubleArray
    fun rotationVectorAccuracy(values: DoubleArray): Double?
    fun gravityDeviceFrame(q: Quaternion): DoubleArray
}

class EnvironmentLabController(context: Context) {
    fun availableChannels(): List<ChannelState>
    fun start(selectedChannels: List<String>, requestedRateHz: Int): String?
    fun stop(); fun snapshot(): LiveState
    fun chartBuffer(channelKey: String): ChartBuffer?
    fun setSink(sink: ((SensorSample) -> Unit)?)
}
```

## 7. sensor/gnss

```kotlin
class GnssRepository(context: Context) {
    data class SkySnapshot(satellites, satelliteCount, usedInFixCount, maxCn0DbHz, statusUpdateNanos)
    data class LiveState(hasPermission, providerEnabled, providerPresent, lastLocation,
        sky, measurementCount, clockCount, nmeaCount, lastClock, clockDiagnostics, running,
        statusTextZh, errorMessage)
    fun supportsMeasurements(): Boolean
    fun hasPermission(): Boolean
    fun isGpsProviderPresent(): Boolean
    fun isGpsProviderEnabled(): Boolean
    fun bindSession(sequencer: (() -> Long)?, sessionStartElapsedRealtimeNanos: Long)
    fun clearSessionBinding()
    fun setMeasurementListener(listener: ((GnssMeasurementRecord) -> Unit)?)
    fun startWarnings(): List<String>
    fun start(includeMeasurements, includeNmea, minIntervalMs, minDistanceMeters,
              onLocation, onClock, onSky, onNmea, onError): String?   // null = 成功
    fun stop()
    fun snapshot(): LiveState
    fun requestSingleUpdate(): Boolean
}

object GnssCapabilityAudit { fun audit(context: Context): GnssAuditReport }
object GnssMeasurementParser {   // 时钟/测量解析 + 伪距/ADR 有效性判定
    fun parseClock(clock, seq, receiveNanos, sessionElapsedNanos): GnssClockRecord
    fun parseMeasurement(measurement, clock, seq, receiveNanos, sessionElapsedNanos, measurementSeq): GnssMeasurementRecord
    fun constellationName(type: Int): String
}
```

## 8. sensor/camera

```kotlin
object CameraCatalog {
    fun cameraIds(context): List<String>                 // 运行时枚举，无硬编码
    fun defaultCameraId(context): String?
    fun describe(context, cameraId): CameraDeviceAudit?
    fun supportedJpegSizes(context, cameraId): List<Size>
    fun supportedRawSizes(context, cameraId): List<Size>
    fun supportedPreviewSizes(context, cameraId): List<Size>
    fun supportedYuvSizes(context, cameraId): List<Size>
    fun nearestSize(candidates, wantWidth, wantHeight): Size?
    fun timestampSourceOf(characteristics): TimestampSourceInfo
    fun timestampSource(context, cameraId): TimestampSourceInfo
    fun capabilityNames(capabilities: IntArray): List<String>
    fun formatName(format: Int): String
    fun lensFacingName(facing: Int): String
    fun hardwareLevelName(level: Int): String
    fun audit(context): CameraAuditReport
}

class CameraController(context: Context) {
    fun availableCameras(): List<String>
    fun openForPreview(cameraId, surface: Surface, width, height): String?   // null = 成功
    fun openForCapture(cameraId, width, height): String?
    fun close(): Unit
    fun snapshot(): PreviewState
    fun captureJpeg(targetDir: File?, onFrame, onError): Boolean
    fun captureJpegTo(targetDir: File, relPrefix: String, onFrame, onError): Boolean
    fun startPeriodicCapture(targetDir: File, periodMs: Long, onFrame, onError): Boolean
    fun stopPeriodicCapture(): Unit
    fun stillCaptureSize(): Size?
}
```

## 9. inspector — 硬件审计

```kotlin
object HardwareInspector {
    fun inspect(context: Context, probeSensors: Boolean = true, probeTimeoutMs: Long = 1500L): HardwareReport
    fun inspectWithProgress(context, probeSensors, probeTimeoutMs, onProgress: (Int, Int) -> Unit): HardwareReport
    fun probeSensor(context, descriptor, timeoutMs = 1500L): SensorProbeReport
}
```

## 10. quality 与 algorithm

```kotlin
object QualityAnalyzer {                     // 纯 JVM（无 android.*），可离线/单测
    const val REPORT_SCHEMA_VERSION = 1
    const val QUALITY_JSON_REL = "quality/quality_report.json"
    const val QUALITY_TEXT_REL = "quality/quality_report.txt"
    fun analyze(sessionDir: File): QualityReport
    fun writeReport(sessionDir: File, report: QualityReport): Boolean
    fun loadCsv(sessionDir: File, relPath: String): List<List<String>>
    fun loadCsv(sessionDir: File, relPath: String, maxLines: Int): List<List<String>>
}

object AlgorithmRegistry {                   // V1.0 全部 RESERVED
    fun descriptors(): List<AlgorithmDescriptor>
    fun offlinePlugins(): List<OfflineAlgorithm>
    fun descriptorById(id: String): AlgorithmDescriptor?
}
interface OfflineAlgorithm { val descriptor: AlgorithmDescriptor; fun run(sessionDir: File, quality: QualityReport?): AlgorithmResult }
```

## 11. UI 契约

| 声明 | 说明 |
|---|---|
| `LabRoot()` | 根 Composable：顶部状态栏 + 9 个 Tab 导航 + 屏幕常亮控制 |
| `LabTab` | `HOME / IMU / ENVIRONMENT / GNSS / VISION / HARDWARE / RECORDING / SESSIONS / QUALITY` |
| 各屏签名 | `fun XxxScreen(modifier: Modifier = Modifier)`，屏内自包含（通过 `applicationContext` 获取引擎） |
| 通用组件 | `SectionCard / DataRow / StatusChip / Tone / ValueTile / EmptyState / ErrorBanner / WarnBanner / InfoBanner`（`ui/common/Components.kt`） |
| 图表 | `WaveformChart(seriesList, labels, unit, ...)`、`MiniBarChart(values, labels, ...)`（`ui/common/Charts.kt`，Canvas 自绘 + 降采样） |
| 权限 | `rememberPermissionRequester(vararg permissions): PermissionRequester`（`granted` + `request()`） |
| 主题 | `AndroidSensorLabTheme(darkTheme = isSystemInDarkTheme())`，`LocalLabColors` 提供图表/状态色 |

## 12. 扩展点（新增模态/算法）

1. **新增数据模态**：在 `core/model` 增加 `XxxRecord : LabRecord`（实现 `relPath/csvHeader/csvRow`）→
   在 `sensor/xxx` 实现 `XxxRecordingSource : RecordingSource` → 在 `RecordingEngine.start()` 装配 →
   `QualityAnalyzer` 增加该文件分析分支 → 新建 `ui/xxx/XxxScreen.kt` 并注册到 `LabTab`。
   **无需修改**存储层与时间基准层。
2. **新增离线算法**：实现 `OfflineAlgorithm` 并在 `AlgorithmRegistry` 注册；输入统一为会话目录，
   PC 侧 Python/MATLAB 原型与 App 内实现共享同一输入契约。
3. **C/C++/JNI**：在 `app/src/main/cpp` 实现同名接口，Kotlin 侧通过 JNI 适配 `OfflineAlgorithm`；
   构建时在 `app/build.gradle.kts` 启用 `externalNativeBuild { cmake { ... } }`。

## 13. 二期新增 API 速查（V1.1）

### 13.1 多摄并发审计

位置：sensor/camera/MultiCameraAudit.kt；模型：core/model/MultiCameraModels.kt。

```kotlin
MultiCameraAudit.audit(context, cameraPermissionGranted, probeConcurrentOpen = true, perProbeTimeoutMs = 2500L)
    : MultiCameraAuditReport
MultiCameraAudit.writeReportFile(context, report): File?
```

模型：LogicalCameraInfo、DeclaredConcurrentSet、ConcurrentOpenAttempt、PerSessionLimit、MultiCameraAuditReport（均实现 toJson()）。
UI：ui/inspector/MultiCameraSection.kt（HardwareScreen 的「多摄并发」页签）。

### 13.2 专业相机采集

位置：sensor/camera/ProCaptureController.kt、CaptureMath.kt、ProCaptureModels.kt；UI：ui/vision/ProCapturePanel.kt。

```kotlin
class ProCaptureController(context: Context)
  fun probe(cameraId: String): Capabilities?        // 能力/参数范围/各格式尺寸
  fun open(cameraId: String): String?               // null=成功，否则中文错误
  fun close(); fun isOpen(): Boolean; fun isBusy(): Boolean
  fun clampManual(ManualSettings, Capabilities): ClampedManual
  // 单帧采集入口见类内 capture* 方法（YUV 全分辨率无损 PNG / RAW DNG / JPEG）
  fun snapshot(): State

// 纯逻辑（已 JVM 单测）：
CaptureMath.clampIso / clampExposureNanos / clampFocusDistanceDiopters / clampZoom
CaptureMath.zoomToCropRegion / cropRegionToZoom / focusDioptersToMeters / exposureFractionToNanos
```

### 13.3 IMU 3D 姿态与融合视图

位置：sensor/imu/AttitudeIntegrator.kt、AttitudeProjection.kt；ui/imu/Attitude3DView.kt；ui/fusion/。

```kotlin
class AttitudeIntegrator  // seed/update/state/reset/setReference/estimateStaticBias
AttitudeProjection.project / projectSegment / bodyCorners / bodyAxes / gravityVector / horizonGrid
@Composable fun Attitude3DView(...)
class FusionController(context)  // start/stop/release/tick(): FusionSnapshot/openCameraPreview/closeCamera
@Composable fun FusionScreen(modifier: Modifier = Modifier)
```

### 13.4 GNSS 本地 ENU 地图与离线底图

位置：sensor/gnss/EnuProjection.kt、EnuMapMath.kt、BasemapManifest.kt、OfflineBasemapStore.kt；ui/gnss/EnuMapView.kt、LocalMapTab.kt。

```kotlin
EnuProjection.originOf / toEnu / toGeo / distanceM / distance3Dm / offsetM
EnuMapMath.gridStepMeters / scaleBarMeters / formatMetersLabel / fitViewport / tileEnuBounds
@Composable fun EnuMapView(track, current, accuracyRadiusM, origin, modifier, basemap, showGrid, showScaleBar)
BasemapManifest.parse(jsonText)
OfflineBasemapStore(context).importFromUri(uri) / list() / select(id) / delete(id)
```

### 13.5 标定链路（App 侧）

位置：calibration/*；ui/calibration/CalibrationScreen.kt；PC：tools/calib/*.py。

```kotlin
class CalibrationCaptureController(context)  // listCameras/startSession/captureFrame/stopSession/dispose
CalibJsonCodec.parse(text): Result          // sensorlab.calibration/v1 严格解析（Success/Failure(errors)）
CalibMath.distortNormalized / transformToCamera / rotate / rowMajorRows3 / reprojectionRms
CalibImportStore(context).importFromUri(uri) / loadFile(file) / saveManualLeverArm(...)
@Composable fun CalibrationScreen(modifier: Modifier = Modifier)
```

PC CLI：python tools/calib/pipeline.py --dataset <dir> --out calibration.json；自检 python tools/calib/selftest.py。
