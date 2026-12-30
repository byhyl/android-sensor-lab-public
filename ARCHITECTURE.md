# Android Sensor Lab V1.0 — 系统架构 (ARCHITECTURE)

## 1. 定位与设计目标

Android Sensor Lab 不是"传感器查看器"，而是**通用移动感知实验平台**：为多传感器融合、
GNSS/INS、视觉惯性、摄影测量与空间智能算法提供**可复现、可追溯、跨设备**的数据与实验底座。

四个硬约束决定了全部架构决策：

1. **跨厂商普适性** — 不硬编码机型/传感器名/Camera ID；一切能力运行时探测、缺失即降级。
2. **数据可追溯性** — 原始时间戳、时钟域、有效性标志、丢包计数必须原样保留并可核查。
3. **采样与 UI 解耦** — 最高 400+ Hz 采样不得被 Compose 重组拖慢；写盘不得阻塞回调线程。
4. **可持续扩展** — 后续 C/C++/JNI、算法插件、新模态可在不改核心契约的前提下接入。

## 2. 分层架构

```
┌──────────────────────────────────────────────────────────────────────┐
│ Presentation  ui/ (Jetpack Compose, Material3, 中文科研仪器风格)      │
│   LabRoot / Home / IMU / Environment / GNSS / Vision /               │
│   HardwareInspector / Recording / SessionBrowser / Quality           │
│   —— 只依赖 Controller 的不可变快照 (LiveState)，按显示帧率轮询        │
├──────────────────────────────────────────────────────────────────────┤
│ Orchestration  recorder/                                             │
│   RecordingEngine (会话生命周期) / SessionWriter (有界队列+写线程)    │
│   RecordingSource 接口 —— 各模态的适配器                             │
├──────────────────────────────────────────────────────────────────────┤
│ Domain  core/model · core/time · core/capability · quality ·         │
│         algorithm · core/viz · core/storage                          │
│   —— 纯数据模型、时间基准、能力探测、质量分析、算法接口、存储布局      │
├──────────────────────────────────────────────────────────────────────┤
│ Providers  sensor/imu · sensor/environment · sensor/gnss ·           │
│            sensor/camera · inspector/                                │
│   —— 唯一接触 Android 框架 API 的层（SensorManager/LocationManager/ │
│      Camera2/PackageManager），输出统一 LabRecord                     │
├──────────────────────────────────────────────────────────────────────┤
│ Platform  Android Framework (API 26..37)                             │
└──────────────────────────────────────────────────────────────────────┘
```

依赖方向从上到下单向；**Domain 不依赖 Providers**（`HardwareInspector` 位于 inspector/，
由它聚合各 Provider 的能力报告，避免 core 反向依赖 sensor）。

## 3. 包结构与职责

| 包 | 职责 | 关键文件 |
|---|---|---|
| `core/model` | 统一数据模型：时钟域、模态、能力证据等级、`LabRecord` 各记录类型、会话/质量/硬件模型 | `Enums.kt`、`LabRecord.kt`、`HardwareModels.kt`、`SessionModels.kt`、`QualityModels.kt` |
| `core/time` | 时间基准：唯一时钟入口、会话快照、GNSS/相机时间换算数学 | `Clock.kt`、`Timebase.kt` |
| `core/capability` | 能力探测：传感器枚举/描述、权限、设备信息、PackageManager 特性 | `SensorCatalog.kt`、`Permissions.kt`、`DeviceInfoProvider.kt` |
| `core/storage` | 会话目录布局、原子写、SHA-256、会话仓库、SAF ZIP 导出 | `SessionStorage.kt`、`SessionRepository.kt`、`SessionExporter.kt` |
| `core/util` | 零依赖 JSON、CSV、统计、格式化、日志环 | `Json.kt`、`Csv.kt`、`Stats.kt`、`Fmt.kt`、`Logx.kt` |
| `core/viz` | 波形环形缓冲与 min/max 保留降采样 | `ChartBuffer.kt` |
| `sensor/imu` | IMU 11 通道采集、姿态数学、实时控制器、录制源 | `ImuLabController.kt`、`AttitudeMath.kt`、`ImuRecordingSource.kt` |
| `sensor/environment` | 光/接近/气压/温度/湿度，区分连续与 on-change | `EnvironmentLabController.kt`、`EnvironmentRecordingSource.kt` |
| `sensor/gnss` | 原生 LocationManager：位置/星座状态/原始测量/时钟/NMEA | `GnssRepository.kt`、`GnssMeasurementParser.kt`、`GnssRecordingSource.kt`、`GnssCapabilityAudit.kt` |
| `sensor/camera` | Camera2 枚举/审计/预览/JPEG/周期采集 | `CameraCatalog.kt`、`CameraController.kt`、`CameraRecordingSource.kt` |
| `inspector` | 全量硬件审计编排与证据分级 | `HardwareInspector.kt` |
| `recorder` | 采集会话编排、有界异步写、存储监控、会话语义 | `RecordingEngine.kt`、`SessionWriter.kt`、`RecordingSource.kt` |
| `quality` | 离线质量分析（纯 JVM，可单测） | `QualityAnalyzer.kt` |
| `algorithm` | 算法插件接口与注册表（V1.0 全部 RESERVED） | `AlgorithmPlugins.kt` |
| `ui` | Compose 界面、主题、通用组件、图表 | `LabRoot.kt`、`ui/common/*`、`ui/*` |

## 4. 统一数据契约

### 4.1 采样与录制分离

- **实时界面**（IMU/GNSS/Vision/Environment 页）使用各自的 `*Controller`，回调线程只写
  环形缓冲与原子计数，UI 通过 `snapshot()` 在显示帧率下取不可变快照 —— 400 Hz 采样不会触发
  每样本一次重组。
- **录制**使用 `RecordingSource` 接口：`RecordingEngine` 在会话开始时把
  `RecordingContext(sessionId, sessionStartElapsedRealtimeNanos, Sequencer)` 和一个
  `sink: (LabRecord) -> Unit` 交给各模态；各模态**只负责把框架回调转成不可变 `LabRecord`**，
  不关心落盘。落盘由 `SessionWriter` 统一负责。

### 4.2 记录类型（`core/model/LabRecord.kt`）

`LabRecord` 是接口，自带 `relPath`（相对会话路径）、`csvHeader()`、`csvRow()`，
因此**新增数据类型不需要修改存储层**：

| 记录 | 落盘位置 |
|---|---|
| `SensorSample` | `imu/<channel>.csv`、`environment/<channel>.csv` |
| `GnssLocationRecord` | `gnss/locations.csv` |
| `GnssSatelliteRecord` | `gnss/satellites.csv` |
| `GnssClockRecord` | `gnss/clock.csv` |
| `GnssMeasurementRecord` | `gnss/measurements.csv` |
| `GnssNmeaRecord` | `gnss/nmea.csv` |
| `CameraFrameRecord` | `camera/frames.csv` |
| `EventRecord` | `system/events.csv` |

`SensorSample` 保留：原始时间戳、时钟域、接收时间、会话相对时间、完整 `values`、
未校准偏差估计、`accuracy`、标志位。**回调数据全部复制**（`values.copyOf()`），
杜绝框架复用 `float[]` 造成的数据污染。

### 4.3 能力证据分级（`CapabilityEvidence`）

任何"能用/不能用"的结论必须落在证据等级上：

```
UNAVAILABLE < DECLARED < ENUMERATED < PERMISSION_GRANTED < REGISTERED < DATA_RECEIVED < QUALITY_VERIFIED
```

硬件审计报告导出本字段，界面用不同颜色 chip 区分"系统声明"与"真的收到数据"。

## 5. 并发与线程模型

```
传感器/相机/GNSS 回调线程 ──> 构造不可变 LabRecord ──> writer.offer()      [绝不阻塞]
                                                       │
                                          ArrayBlockingQueue(cap=60000)
                                                       │
                        sensorlab-session-writer (单线程) ──> 每文件 BufferedWriter(64KB)
                                                       │
                                              会话结束时 close(): flush/drain/SHA-256/manifest

UI 线程 (Compose) ── LaunchedEffect(50ms) ──> controller.snapshot() ──> 重组
RecordingEngine ticker (500ms, Dispatchers.Default) ──> StateFlow<RecordingStatus> ──> UI
```

- **有界队列 + 显式丢弃计数**：队列满时 `droppedQueueFull` 递增，并每 1 s 最多写一条
  `QUEUE_OVERFLOW` 事件（不刷爆事件文件）。
- **写错误不静默**：`writeErrors` 计数 + `notes`；写入线程只做 IO。
- **会话状态在 Application 作用域**：旋转/字体缩放/深色模式切换不会中断采集；
  `MainActivity.onStop()` 在非配置变更时调用 `stopForForegroundLoss()` 显式停止（V1.0 前台采集契约）。
- **写文件顺序**：单写线程保证同文件行序 = 入队顺序；跨模态顺序用全局 `seq` 恢复。

## 6. 降级与容错策略

| 情形 | 行为 |
|---|---|
| 传感器不存在 | 通道标记 `available=false`，UI 显示"不可用"，录制时跳过该通道 |
| 权限被拒（相机/定位） | 该模态不启动，写 `PERMISSION_DENIED`/`SENSOR_REGISTER_FAILED` 事件，其余模态继续 |
| 高频权限缺失（API 31+） | 请求被系统限幅到 ~200 Hz，UI 明确提示，实际频率由质量报告核实 |
| 相机被占用/打开失败 | 模态启动失败返回中文原因，会话仍继续 |
| GNSS 室内无星 | `location` 无行或极少；`gnss/clock.csv` 可能为空；UI/报告标记"等待室外天空视野" |
| 存储不足（<256 MB） | 启动前直接拒绝；运行中 WARN 事件 + UI 提示，用户可停止 |
| 队列溢出 | 计数 + 事件，不静默 |
| App 被杀（崩溃/OOM） | 目录与已写 CSV 保留；无 manifest 的会话在浏览器中标记"未完成会话" |
| 设备无某类传感器（如气压计） | 正常降级，不阻塞工程 |

## 7. 扩展点

### 7.1 C/C++/JNI/CMake 预留

- V1.0 不引入 NDK；`app/build.gradle.kts` 未启用 `externalNativeBuild`。
- 预留路径：`app/src/main/cpp/`（新建）+ `externalNativeBuild { cmake { path = ... } }`，
  接口边界为 `algorithm/` 下的纯 Kotlin 接口（`OfflineAlgorithm`/`AttitudeEstimator`），
  Native 实现通过 JNI 暴露同一接口即可。
- 数据边界：算法输入统一为**会话目录**（CSV/JSON），因此 C++/Python/MATLAB 原型可以完全
  在 PC 侧先验证，再把相同输入契约移植到 JNI。

### 7.2 新模态接入步骤

1. 在 `core/model` 新增 `XxxRecord : LabRecord`（实现 `relPath/csvHeader/csvRow`）；
2. 在 `sensor/xxx/` 实现 `XxxRecordingSource : RecordingSource`；
3. `RecordingEngine.start()` 按配置装配该 Source；
4. `quality/QualityAnalyzer` 按需增加该文件的分析分支；
5. UI 新建 `ui/xxx/XxxScreen.kt`，在 `LabTab` 注册。

**无需修改**存储层、时间基准层、导航核心。

### 7.3 算法插件

`algorithm/AlgorithmPlugins.kt` 定义 `OfflineAlgorithm` + `AlgorithmResult` +
`AlgorithmRegistry`。V1.0 注册表全部为 `RESERVED`（Allan 方差、六位置标定、磁椭球拟合、
时间偏移估计、GNSS/INS 松组合、视觉惯性初始化），接口已就绪但**不声称已实现**。

## 8. 关键取舍

| 决策 | 理由 |
|---|---|
| 单 Gradle module + package 边界 | 满足模块化要求，避免 V1.0 的构建复杂度；包边界已按未来子模块划分 |
| 零第三方依赖（JSON/CSV/图表自实现） | 离线环境可构建、可单测、无供应链风险；Compose 图表自绘保证降采样可控 |
| 自研轻量导航（枚举 + saveable state） | 无 navigation-compose 依赖；9 个页面无需复杂路由 |
| CSV 每通道一文件 | 列数固定、可直接 pandas 读取、便于分模态并行分析 |
| 原始时钟不重写 | 可追溯性优先；同步只在诊断层做，不污染原始数据 |
| Foreground-only 录制 | 未验证锁屏持续采集，禁止宣称支持；V1.1 可用前台服务扩展 |

## 9. 构建与版本基线

| 项 | 版本 | 说明 |
|---|---|---|
| Gradle | 9.6.0 | 复用已有 wrapper 分发（阿里云镜像 + SHA-256 校验） |
| AGP | 9.5.2 | 与已验证的 00_EnvironmentTest 一致 |
| Kotlin | 2.2.10 | 内置 Kotlin 支持（AGP 9） |
| Compose BOM | 2026.02.01 | ui 1.10.4 / material3 1.4.0 |
| compileSdk / targetSdk | 37 | 与已验证工程一致 |
| minSdk | 26 | 需求指定 |
| JDK | JetBrains JBR 25.0.4 | Android Studio Rabbit 2 自带 |

## 10. 二期（V1.1）扩展

> 二期在**不改动** V1.0 分层与数据契约的前提下增量扩展；约束不变（无 INTERNET、无新增依赖、
> 无 OpenCV/NDK、能力运行时探测、缺失降级、不伪造参数）。

### 10.1 新增包与职责

| 包/文件 | 层 | 职责 |
|---|---|---|
| `core/model/MultiCameraModels.kt` | Domain | 多摄并发审计模型（逻辑相机/声明并发集合/open 探测/每会话上界），JSON 可导出 |
| `sensor/camera/MultiCameraAudit.kt` | Provider | 纯 Camera2 运行时审计：可见相机、物理相机 ID、`getConcurrentCameraIds`、真实并发 open、StreamConfigurationMap 上界；证据不足返回 null |
| `sensor/camera/ProCaptureController.kt` + `CaptureMath.kt` + `ProCaptureModels.kt` | Provider + 纯逻辑 | 专业采集：全分辨率 YUV→无损 PNG、RAW→DNG、手动曝光/ISO/AF/MF/变焦请求构造与能力探测；纯逻辑（钳位/crop/YUV 转换）可 JVM 单测 |
| `sensor/imu/AttitudeIntegrator.kt` + `AttitudeProjection.kt` | 纯逻辑 | 陀螺四元数积分/漂移度量；3D 透视投影与线段裁剪 |
| `ui/imu/Attitude3DView.kt` | Presentation | 自研 Compose Canvas 3D 姿态视图（参考姿态 vs 积分姿态，漂移标注） |
| `ui/fusion/FusionController.kt` + `FusionScreen.kt` | Presentation | 多模态融合视图：单一 80 ms ticker 快照聚合相机/IMU/GNSS/环境/采集计数 |
| `sensor/gnss/EnuProjection.kt` + `EnuMapMath.kt` | 纯逻辑 | WGS84↔本地 ENU 正反算、1-2-5 网格/比例尺/视口适配数学 |
| `sensor/gnss/BasemapManifest.kt` + `OfflineBasemapStore.kt` | 纯逻辑 + Provider | 离线底图包（`sensorlab.basemap/v1`）严格解析校验与 SAF 导入/存储；不联网 |
| `ui/gnss/EnuMapView.kt` + `LocalMapTab.kt` | Presentation | 本地米制地图 Canvas 渲染与 GNSS 页面签（轨迹/精度/底图管理） |
| `calibration/*` | Domain + Provider | 标定数据集采集（全分辨率 PNG、棋盘规格、手动参数、IMU/GNSS 元数据）、`calibration.json` 严格解析、App 侧独立重投影验证、手工杆臂存储 |
| `ui/calibration/CalibrationScreen.kt` | Presentation | 标定采集 / 参数展示 / AR 投影验证页 |
| `tools/calib/*.py` | PC 侧 | 纯 numpy 标定流水线（PNG 编解码、棋盘角点、张正友内参+畸变、多摄外参、手眼旋转、合成自检） |

### 10.2 关键决策

1. **证据链不降级**：多摄并发结论只来自运行时探测；`getConcurrentCameraIds` 为空不等于硬件不支持；
   App 不可见相机不计入能力。三后置并发在可见后置相机 <3 时为 `null`（证据不足），不猜造。
2. **专业采集独立会话**：`ProCaptureController` 使用独立 Camera2 会话，进入专业采集前由 Vision 页释放预览会话；
   不修改 V1.0 `CameraController` 的既有 public API（仅增量）。
3. **3D 渲染零依赖**：自研四元数→投影矩阵→Canvas 线框渲染；帧循环与数据采样解耦（slerp 平滑），
   漂移 = 纯陀螺积分姿态与系统旋转矢量参考的夹角，参考姿态本身含平台误差，报告中如实说明。
4. **融合视图单快照**：一个 80 ms ticker 生成不可变 `FusionSnapshot`，所有面板读同一快照，
   避免各面板独立刷新造成的时间错位；实测刷新率由时间戳滑动窗口给出。
5. **ENU 分层**：纯数学（投影/网格/视口）与 Android 数据源/渲染分离，保证 JVM 单测覆盖；
   离线底图只做本地 zip 导入，格式 `sensorlab.basemap/v1`（见 `CALIBRATION_FORMAT.md` 与报告 03）。
6. **标定链路跨端契约**：App 采集数据集与 `calibration.json` 由 `CALIBRATION_FORMAT.md` 冻结；
   相机↔GNSS 杆臂公共 API 不可得 → `unavailable` + 需物理测量；IMU-相机手眼只解旋转，
   平移因 IMU 无绝对参考标 `translation_valid=false`。

### 10.3 二期明确未做/待真机

- 真机运行时验证：多摄并发实测、RAW/DNG 落盘可用性、手动参数实际生效、GNSS 室外定位、
  融合页 10–20 Hz 稳定性、标定真实精度、UI 截图。
- 相机内参/畸变/外参不来自设备 API：必须离线标定；App 不生成也不填充任何模拟值。
- 无后台/锁屏采集（延续 V1.0 前台采集契约）。
- 离线底图为**用户自备** zip 包，不内置任何地图数据、不联网。
