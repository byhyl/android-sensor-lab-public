package com.sensorlab.android.inspector

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.os.Build
import android.os.SystemClock
import com.sensorlab.android.core.capability.DeviceInfoProvider
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.CameraAuditReport
import com.sensorlab.android.core.model.CapabilityEvidence
import com.sensorlab.android.core.model.ConnectivityAudit
import com.sensorlab.android.core.model.DeviceInfo
import com.sensorlab.android.core.model.GnssAuditReport
import com.sensorlab.android.core.model.HardwareReport
import com.sensorlab.android.core.model.PermissionStatus
import com.sensorlab.android.core.model.SensorDescriptor
import com.sensorlab.android.core.model.SensorProbeReport
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.sensor.camera.CameraCatalog
import com.sensorlab.android.sensor.gnss.GnssCapabilityAudit
import java.util.Locale
import java.util.TimeZone

/**
 * Full hardware audit orchestrator (owner: Hardware Inspector module).
 *
 * Aggregates the sensor catalogue, package manager features, camera audit, GNSS audit and
 * connectivity audit into one exportable [HardwareReport]. Every claim carries its
 * CapabilityEvidence level: declared -> enumerable -> permission -> registered -> data received.
 *
 * Implementation notes:
 *  - Must never throw; failures are captured in the report notes/errors.
 *  - Must distinguish "system declares", "app can enumerate", "permission granted",
 *    "registration succeeded", "data actually received", "quality verified".
 *  - Vendor custom sensor types are enumerated only, never interpreted.
 *  - Sensor sample *values* are never interpreted; they are only used to prove that callbacks arrive.
 */
object HardwareInspector {

    /** Schema version of [HardwareReport] produced by this implementation. */
    const val SCHEMA_VERSION: Int = 1

    private const val TAG = "HardwareInspector"

    /**
     * Runs the complete audit synchronously (call from a background thread; it can take seconds
     * when [probeSensors] is true because every sensor is registered for a short window).
     *
     * This function never throws.
     *
     * @param probeSensors when true every enumerated sensor is registered briefly to prove whether
     *        data actually arrives (slow: up to [probeTimeoutMs] per sensor).
     */
    fun inspect(
        context: Context,
        probeSensors: Boolean = true,
        probeTimeoutMs: Long = 1500L,
    ): HardwareReport = inspectSafely(context, probeSensors, probeTimeoutMs, null)

    /**
     * Same as [inspect] but reports progress of the sensor probe phase.
     *
     * [onProgress] is invoked from the calling thread after each sensor probe completes, with the
     * number of completed probes, the total and the descriptor that was just processed. It must be
     * cheap and must not block (UI screens should post to the main thread themselves).
     */
    fun inspectWithProgress(
        context: Context,
        probeSensors: Boolean,
        probeTimeoutMs: Long,
        onProgress: ((completed: Int, total: Int, current: SensorDescriptor) -> Unit)?,
    ): HardwareReport = inspectSafely(context, probeSensors, probeTimeoutMs, onProgress)

    /**
     * Probes one sensor by registering a listener and waiting for samples. Never throws.
     *
     * Unlike [inspect] this creates its own callback thread, so it is safe to call from any thread.
     */
    fun probeSensor(
        context: Context,
        descriptor: SensorDescriptor,
        timeoutMs: Long = 1500L,
    ): SensorProbeReport = try {
        SensorProber.probe(context.applicationContext ?: context, descriptor, timeoutMs)
    } catch (t: Throwable) {
        Logx.e(TAG, "probeSensor failed for ${descriptor.channelKey}", t)
        SensorProbeReport(
            descriptor = descriptor,
            evidence = CapabilityEvidence.UNAVAILABLE,
            registered = false,
            samplesReceived = 0,
            observedRateHz = null,
            firstSampleTimestampNanos = null,
            lastSampleTimestampNanos = null,
            errorMessage = "传感器探针异常：${describeError(t)}",
            note = "探针在内部异常后安全终止，未取得任何数据。",
        )
    }

    // ------------------------------------------------------------------ orchestration

    private fun inspectSafely(
        context: Context,
        probeSensors: Boolean,
        probeTimeoutMs: Long,
        onProgress: ((completed: Int, total: Int, current: SensorDescriptor) -> Unit)?,
    ): HardwareReport = try {
        inspectInternal(context, probeSensors, probeTimeoutMs, onProgress)
    } catch (t: Throwable) {
        Logx.e(TAG, "hardware inspect failed catastrophically", t)
        fatalReport(t)
    }

    private fun inspectInternal(
        context: Context,
        probeSensors: Boolean,
        probeTimeoutMs: Long,
        onProgress: ((completed: Int, total: Int, current: SensorDescriptor) -> Unit)?,
    ): HardwareReport {
        val app = context.applicationContext ?: context
        val notes = ArrayList<String>()
        val startedAtElapsed = SystemClock.elapsedRealtime()
        Logx.i(TAG, "inspect start probeSensors=$probeSensors probeTimeoutMs=$probeTimeoutMs")

        // 1. Device identity (static facts only, no hardware identifiers).
        val device = runCatching { DeviceInfoProvider.collect(app) }.getOrElse { t ->
            notes.add("设备信息采集异常，已降级为 Build 静态字段：${describeError(t)}")
            fallbackDeviceInfo()
        }

        // 2. Runtime permissions.
        val permissions = runCatching { Permissions.snapshot(app) }.getOrElse { t ->
            notes.add("权限快照读取异常，全部按未授予处理：${describeError(t)}")
            fallbackPermissions()
        }

        // 3. Sensor catalogue.
        val descriptors = runCatching { SensorCatalog.enumerate(app) }.getOrElse { t ->
            notes.add("传感器枚举异常：${describeError(t)}")
            emptyList()
        }
        val sensorManagerAvailable = runCatching { SensorCatalog.sensorManager(app) }.getOrNull() != null
        when {
            !sensorManagerAvailable -> notes.add(
                "SensorManager 服务不可用：本机未提供传感器服务（模拟器/定制系统），传感器部分没有任何可用结论。"
            )
            descriptors.isEmpty() -> notes.add(
                "SensorManager 未枚举到任何传感器：清单为空只说明 App 看不到传感器，不代表设备没有传感器。"
            )
        }

        // 4. Sensor probes (the only source of REGISTERED / DATA_RECEIVED evidence).
        val probes: List<SensorProbeReport> = if (probeSensors) {
            if (descriptors.isEmpty()) {
                notes.add("未执行注册探针：没有可探测的传感器。")
                emptyList()
            } else {
                notes.add(
                    "注册探针：${descriptors.size} 个传感器逐个注册监听，单个最长等待 $probeTimeoutMs ms；" +
                        "采样周期优先取 minDelay，未声明时按 10 ms。仅统计回调数量与时间戳，不解释采样值。"
                )
                try {
                    SensorProber.probeAll(app, descriptors, probeTimeoutMs, onProgress)
                } catch (t: Throwable) {
                    notes.add("传感器探针整体异常，已降级为仅枚举：${describeError(t)}")
                    descriptors.map { SensorProber.enumeratedReport(it) }
                }
            }
        } else {
            notes.add(
                "本次为快速枚举：${descriptors.size} 个传感器仅枚举，未注册监听，" +
                    "因此不存在“注册成功/实际收到数据”的证据，也不应据此认为传感器不可用。"
            )
            descriptors.map { SensorProber.enumeratedReport(it) }
        }

        // 5. PackageManager declarations.
        val features = runCatching { DeviceInfoProvider.featureSnapshot(app) }.getOrElse { t ->
            notes.add("PackageManager 特性快照读取异常：${describeError(t)}")
            emptyMap()
        }

        // 6. Camera / GNSS / connectivity (owned by other modules; every call is isolated).
        val camera = collectCameraAudit(app, permissions, notes)
        val gnss = collectGnssAudit(app, permissions, notes)
        val connectivity = try {
            ConnectivityAuditor.audit(app)
        } catch (t: Throwable) {
            notes.add("连接性审计异常，已降级为空结果：${describeError(t)}")
            emptyConnectivity("连接性审计异常：${describeError(t)}")
        }

        // 7. Cross checks and honest limitations.
        appendProbeSummary(probes, probeSensors, notes)
        sensorFeatureCrossCheck(features, descriptors, notes)

        val vendorCount = descriptors.count { it.isVendorCustomType }
        if (vendorCount > 0) {
            notes.add("清单包含 $vendorCount 个厂商自定义类型（type ≥ 10000）：仅枚举并确认是否收到数据，不解释数值语义。")
        }

        val maxDeclaredRate = descriptors.mapNotNull { it.declaredMaxRateHz }.maxOrNull()
        if (maxDeclaredRate != null && maxDeclaredRate > Permissions.HIGH_RATE_THRESHOLD_HZ) {
            val rateNote = Permissions.highRateNote(app, maxDeclaredRate.toInt().coerceAtLeast(201))
            notes.add("本机声明最高采样率 ${Fmt.number(maxDeclaredRate, 0)} Hz。${rateNote ?: ""}")
        }

        if (device.isEmulator) {
            notes.add("检测到模拟器/虚拟设备特征：传感器与相机数据来自虚拟 HAL，本报告不能代表真机硬件能力。")
        }
        if (!permissions.camera) {
            notes.add("相机运行时权限未授予：Camera2 审计可能只能给出权限层面的结论，不能验证实际取图。")
        }
        if (!permissions.fineLocation) {
            notes.add("精确定位权限未授予：GNSS 审计只能报告 Provider/能力声明，不能验证实际定位输出。")
        }
        if (!permissions.highSamplingRateSensorsGranted && permissions.highSamplingRateSensorsApplies) {
            notes.add("缺少 HIGH_SAMPLING_RATE_SENSORS：Android 12+ 会把 >200 Hz 的请求限幅到约 200 Hz。")
        }

        notes.add(
            "证据等级：系统声明(DECLARED) < App 可枚举(ENUMERATED) < 权限已授予(PERMISSION_GRANTED) < " +
                "注册成功(REGISTERED) < 实际收到数据(DATA_RECEIVED) < 质量校验通过(QUALITY_VERIFIED)；本报告不包含质量校验结论。"
        )
        notes.add("传感器时间戳为 SensorEvent.timestamp（CLOCK_BOOTTIME 纳秒域），本报告不把它与其他时钟域混用。")
        if (probeSensors) {
            notes.add("事件型(on-change)/单次触发(one-shot)/特殊触发传感器在静置时可能没有回调：“注册成功但无数据”不等于硬件故障。")
        }
        notes.add("隐私：本报告不读取 IMEI/序列号/MAC/SSID 等硬件标识；连接性审计只读接口可用性，不做扫描。")
        notes.add("审计耗时 ${SystemClock.elapsedRealtime() - startedAtElapsed} ms。")

        val report = HardwareReport(
            schemaVersion = SCHEMA_VERSION,
            generatedAtUtcMillis = System.currentTimeMillis(),
            device = device,
            permissions = permissions,
            sensors = probes,
            packageManagerFeatures = features,
            camera = camera,
            gnss = gnss,
            connectivity = connectivity,
            notes = notes,
        )
        Logx.i(
            TAG,
            "inspect done sensors=${probes.size} features=${features.size} cameras=${camera.cameras.size} " +
                "cost=${SystemClock.elapsedRealtime() - startedAtElapsed}ms",
        )
        return report
    }

    // ------------------------------------------------------------------ sub-system audits

    private fun collectCameraAudit(
        context: Context,
        permissions: PermissionStatus,
        notes: MutableList<String>,
    ): CameraAuditReport = try {
        val report = CameraCatalog.audit(context)
        if (!report.permissionGranted) {
            notes.add("相机审计返回“权限未授予”，相机能力结论仅代表系统声明，不代表可实际取图。")
        }
        if (!report.auditCompleted) {
            notes.add("相机审计未完成：${report.errorMessage ?: "未知原因"}。")
        }
        report
    } catch (t: Throwable) {
        Logx.w(TAG, "camera audit isolated failure", t)
        notes.add("相机审计模块异常（已隔离，不影响其余硬件结论）：${describeError(t)}")
        CameraAuditReport(
            cameraIds = emptyList(),
            cameras = emptyList(),
            permissionGranted = permissions.camera,
            auditCompleted = false,
            errorMessage = "Camera2 审计异常：${describeError(t)}",
            notes = listOf(
                "相机审计模块抛出异常，本报告不包含任何相机能力结论。",
                "Camera2 审计需要相机访问权限，且设备必须提供 Camera2 实现。",
            ),
        )
    }

    private fun collectGnssAudit(
        context: Context,
        permissions: PermissionStatus,
        notes: MutableList<String>,
    ): GnssAuditReport = try {
        val report = GnssCapabilityAudit.audit(context)
        if (report.errorMessage != null) {
            notes.add("GNSS 审计报告了错误：${report.errorMessage}")
        }
        if (!permissions.fineLocation) {
            notes.add("GNSS 能力审计在无定位权限下执行：Provider 开关与原始测量能力可能不可读。")
        }
        report
    } catch (t: Throwable) {
        Logx.w(TAG, "gnss audit isolated failure", t)
        notes.add("GNSS 审计模块异常（已隔离，不影响其余硬件结论）：${describeError(t)}")
        fallbackGnssReport("GNSS 审计异常：${describeError(t)}")
    }

    private fun appendProbeSummary(
        probes: List<SensorProbeReport>,
        probed: Boolean,
        notes: MutableList<String>,
    ) {
        if (probes.isEmpty()) return
        if (probed) {
            val data = probes.count { it.evidence == CapabilityEvidence.DATA_RECEIVED }
            val registered = probes.count { it.evidence == CapabilityEvidence.REGISTERED }
            val unavailable = probes.count { it.evidence == CapabilityEvidence.UNAVAILABLE }
            notes.add(
                "探针汇总：${probes.size} 个传感器中，实际收到数据 $data 个、" +
                    "注册成功但无回调 $registered 个、注册失败/不可用 $unavailable 个。"
            )
        } else {
            notes.add("枚举汇总：${probes.size} 个传感器处于“App 可枚举”等级，未执行注册探针。")
        }
    }

    /** Compares PackageManager feature declarations against the SensorManager catalogue. */
    private fun sensorFeatureCrossCheck(
        features: Map<String, Boolean>,
        descriptors: List<SensorDescriptor>,
        notes: MutableList<String>,
    ) {
        val checks = listOf(
            Triple(PackageManager.FEATURE_SENSOR_ACCELEROMETER, Sensor.TYPE_ACCELEROMETER, "加速度计"),
            Triple(PackageManager.FEATURE_SENSOR_GYROSCOPE, Sensor.TYPE_GYROSCOPE, "陀螺仪"),
            Triple(PackageManager.FEATURE_SENSOR_COMPASS, Sensor.TYPE_MAGNETIC_FIELD, "磁力计"),
            Triple(PackageManager.FEATURE_SENSOR_BAROMETER, Sensor.TYPE_PRESSURE, "气压计"),
            Triple(PackageManager.FEATURE_SENSOR_LIGHT, Sensor.TYPE_LIGHT, "光线传感器"),
            Triple(PackageManager.FEATURE_SENSOR_PROXIMITY, Sensor.TYPE_PROXIMITY, "接近传感器"),
        )
        for ((feature, type, label) in checks) {
            if (features[feature] == true && descriptors.none { it.type == type }) {
                notes.add("系统声明支持$label（$feature），但 SensorManager 未枚举到对应传感器（可能被系统/厂商策略屏蔽）。")
            }
        }
    }

    // ------------------------------------------------------------------ fallbacks (never throw)

    private fun fatalReport(t: Throwable): HardwareReport {
        val message = "硬件审计整体失败：${describeError(t)}"
        return HardwareReport(
            schemaVersion = SCHEMA_VERSION,
            generatedAtUtcMillis = System.currentTimeMillis(),
            device = fallbackDeviceInfo(),
            permissions = fallbackPermissions(),
            sensors = emptyList(),
            packageManagerFeatures = emptyMap(),
            camera = CameraAuditReport(
                cameraIds = emptyList(),
                cameras = emptyList(),
                permissionGranted = false,
                auditCompleted = false,
                errorMessage = message,
                notes = listOf("相机审计未执行：整体审计失败。"),
            ),
            gnss = fallbackGnssReport(message),
            connectivity = emptyConnectivity("连接性审计未执行：整体审计失败。"),
            notes = listOf(message, "本报告为失败降级结果，不包含任何硬件结论。"),
        )
    }

    private fun fallbackDeviceInfo(): DeviceInfo = DeviceInfo(
        manufacturer = Build.MANUFACTURER ?: "unknown",
        brand = Build.BRAND ?: "unknown",
        model = Build.MODEL ?: "unknown",
        device = Build.DEVICE ?: "unknown",
        product = Build.PRODUCT ?: "unknown",
        hardware = Build.HARDWARE ?: "unknown",
        board = Build.BOARD ?: "unknown",
        androidRelease = Build.VERSION.RELEASE ?: "unknown",
        sdkInt = Build.VERSION.SDK_INT,
        securityPatch = Build.VERSION.SECURITY_PATCH,
        supportedAbis = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
        primaryAbi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "unknown",
        socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null,
        socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null,
        isEmulator = false,
        totalRamBytes = 0L,
        availableRamBytes = 0L,
        totalStorageBytes = 0L,
        availableStorageBytes = 0L,
        screenWidthPx = 0,
        screenHeightPx = 0,
        screenDensityDpi = 0,
        locale = Locale.getDefault().toLanguageTag(),
        timeZoneId = TimeZone.getDefault().id,
    )

    private fun fallbackPermissions(): PermissionStatus = PermissionStatus(
        camera = false,
        fineLocation = false,
        coarseLocation = false,
        highSamplingRateSensorsGranted = false,
        highSamplingRateSensorsDeclared = false,
        highSamplingRateSensorsApplies = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        notification = false,
        storageNote = "权限快照读取失败，全部权限按未授予处理；不得据此认为权限已授予。",
    )

    private fun fallbackGnssReport(errorMessage: String): GnssAuditReport = GnssAuditReport(
        locationManagerPresent = false,
        gpsProviderEnabled = false,
        gpsProviderPresent = false,
        networkProviderPresent = false,
        passiveProviderPresent = false,
        gnssCapabilities = emptyList(),
        gnssCapabilityBits = 0L,
        supportsMeasurements = false,
        supportsNavigationMessages = false,
        supportsAntennaInfo = false,
        antennaInfoCount = 0,
        yearOfHardware = null,
        nmeaSupported = false,
        minDistanceSupported = null,
        accuracySupported = null,
        notes = listOf("GNSS 能力审计模块失败，本报告不包含任何 GNSS 结论。"),
        errorMessage = errorMessage,
    )

    private fun emptyConnectivity(errorNote: String): ConnectivityAudit = ConnectivityAudit(
        usbHostSupported = false,
        usbDeviceCount = 0,
        bluetoothSupported = false,
        bluetoothEnabled = false,
        bleSupported = false,
        bleScannerAvailable = false,
        wifiSupported = false,
        wifiEnabled = false,
        nfcSupported = false,
        nfcEnabled = false,
        gpsFeature = false,
        accelerometerFeature = false,
        gyroscopeFeature = false,
        compassFeature = false,
        barometerFeature = false,
        lightSensorFeature = false,
        proximitySensorFeature = false,
        cameraFeature = false,
        cameraAnyFeature = false,
        telephonyFeature = false,
        sensorHighRateFeature = false,
        notes = listOf(errorNote),
    )

    private fun describeError(t: Throwable): String =
        "${t.javaClass.simpleName}: ${t.message ?: "无详细信息"}"
}
