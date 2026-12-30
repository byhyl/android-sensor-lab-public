package com.sensorlab.android.sensor.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import com.sensorlab.android.core.model.ConcurrentOpenAttempt
import com.sensorlab.android.core.model.DeclaredConcurrentSet
import com.sensorlab.android.core.model.LogicalCameraInfo
import com.sensorlab.android.core.model.MultiCameraAuditReport
import com.sensorlab.android.core.model.PerSessionLimit
import com.sensorlab.android.core.util.Logx
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Phase 2 任务 A — 多摄并发能力审计。
 *
 * 只使用 Camera2 公共 API，全部结论基于运行时探测：
 * 1) App 可见相机枚举与面向/硬件级别/物理相机 ID；
 * 2) CameraManager.getConcurrentCameraIds（API 30+）声明可并发的逻辑相机集合；
 * 3) 对声明集合与后置相机组合做真实并发 open 探测（打开/关闭，记录失败原因）；
 * 4) 每相机每格式的最大分辨率与 StreamConfigurationMap.getOutputMinFrameDuration 推导的最大分辨率 FPS。
 *
 * 诚实性约束：
 * - Camera2 不公开同时配置多个流组合的保证列表，因此会话级并发流限制只能给出探测到的事实；
 * - App 不可见（系统隐藏）的相机不属于第三方 App 可用范围，不能据此宣称硬件支持；
 * - 证据不足时 MultiCameraAuditReport.threeRearConcurrentPossible 必须为 null，不得猜造。
 */
object MultiCameraAudit {

    private const val TAG = "MultiCameraAudit"

    /** 执行完整审计。相机权限未授予时只做声明层审计，不做实际 open 探测。 */
    fun audit(
        context: Context,
        cameraPermissionGranted: Boolean,
        probeConcurrentOpen: Boolean = true,
        perProbeTimeoutMs: Long = 2500L,
    ): MultiCameraAuditReport {
        val generatedAt = System.currentTimeMillis()
        val manager = cameraManager(context)
        if (manager == null) {
            return MultiCameraAuditReport(
                generatedAtUtcMillis = generatedAt,
                appVisibleCameraIds = emptyList(),
                cameras = emptyList(),
                concurrentSetsDeclared = emptyList(),
                concurrentOpenAttempts = emptyList(),
                perSessionLimits = emptyList(),
                rearCameraCount = 0,
                threeRearConcurrentPossible = null,
                verdict = "CameraManager 不可用：无法枚举相机，多摄并发能力无法判定。",
                evidence = listOf("Context.getSystemService(CAMERA_SERVICE) 返回 null"),
                notes = listOf("无相机管理服务时不能宣称任何并发能力。"),
            )
        }
        val ids: List<String> = try {
            manager.cameraIdList.toList()
        } catch (t: Throwable) {
            Logx.w(TAG, "cameraIdList failed", t)
            emptyList()
        }
        if (ids.isEmpty()) {
            return MultiCameraAuditReport(
                generatedAtUtcMillis = generatedAt,
                appVisibleCameraIds = emptyList(),
                cameras = emptyList(),
                concurrentSetsDeclared = emptyList(),
                concurrentOpenAttempts = emptyList(),
                perSessionLimits = emptyList(),
                rearCameraCount = 0,
                threeRearConcurrentPossible = null,
                verdict = "App 未枚举到任何相机：无法判定多摄并发能力。",
                evidence = listOf("CameraManager.cameraIdList 返回空列表"),
                notes = listOf("可能是相机权限被拒或系统策略限制。"),
            )
        }
        val cameras = ids.mapNotNull { id ->
            try {
                readCamera(manager, id)
            } catch (t: Throwable) {
                Logx.w(TAG, "readCamera(" + id + ") failed", t)
                null
            }
        }
        val declared = declaredConcurrentSets(manager)
        val limits = ids.flatMap { id ->
            try {
                perSessionLimits(manager, id)
            } catch (t: Throwable) {
                Logx.w(TAG, "perSessionLimits(" + id + ") failed", t)
                emptyList()
            }
        }

        val evidence = ArrayList<String>()
        val notes = ArrayList<String>()
        evidence.add("Android API " + Build.VERSION.SDK_INT + "；App 可见相机 ID = " + ids)
        evidence.add("CameraManager.getConcurrentCameraIds 声明集合数 = " + declared.size)
        for (set in declared) {
            evidence.add("声明可并发集合: " + set.cameraIds)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            notes.add("Android 11 (API 30) 以下没有 getConcurrentCameraIds()，无法从系统声明层判断并发组合。")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            notes.add("Android 9 (API 28) 以下没有 getPhysicalCameraIds()，逻辑相机不暴露物理镜头 ID。")
        }
        notes.add("Camera2 公共 API 不提供多流组合保证表；每会话分辨率/FPS 上界来自 StreamConfigurationMap，实际并发流需设备实测。")

        val attempts = ArrayList<ConcurrentOpenAttempt>()
        if (probeConcurrentOpen && cameraPermissionGranted) {
            val candidates = probeCandidates(cameras, declared, ids)
            for (candidate in candidates) {
                attempts.add(probeOpen(manager, candidate, perProbeTimeoutMs))
            }
            if (attempts.isEmpty()) {
                notes.add("没有可探测的并发相机组合（声明集合为空且可见相机不足两个）。")
            }
        } else if (!cameraPermissionGranted) {
            notes.add("未授予相机权限：仅做声明层审计，未执行实际并发 open 探测。")
        }
        for (attempt in attempts) {
            val failureText = if (attempt.failures.isEmpty()) "" else "，失败=" + attempt.failures
            evidence.add(
                "并发 open 探测 " + attempt.requestedCameraIds + " → opened=" + attempt.openedCameraIds +
                    failureText + "（" + attempt.elapsedMs + " ms）"
            )
        }

        val rear = cameras.filter { it.lensFacing == "back" }
        val rearIds = rear.map { it.cameraId }
        val target = rearIds.take(3)
        val threeRearPossible: Boolean? = if (target.size < 3) {
            null
        } else {
            attempts.firstOrNull { it.requestedCameraIds.containsAll(target) }?.allOpened
        }
        val verdict = buildVerdict(rearIds, threeRearPossible, cameraPermissionGranted)
        if (!cameraPermissionGranted) {
            notes.add("相机权限未授予时，所有并发结论仅代表声明层证据。")
        }
        return MultiCameraAuditReport(
            generatedAtUtcMillis = generatedAt,
            appVisibleCameraIds = ids,
            cameras = cameras,
            concurrentSetsDeclared = declared,
            concurrentOpenAttempts = attempts,
            perSessionLimits = limits,
            rearCameraCount = rearIds.size,
            threeRearConcurrentPossible = threeRearPossible,
            verdict = verdict,
            evidence = evidence,
            notes = notes,
        )
    }

    private fun buildVerdict(
        rearIds: List<String>,
        threeRearPossible: Boolean?,
        permissionGranted: Boolean,
    ): String {
        if (rearIds.size < 3) {
            return "App 仅可见 " + rearIds.size + " 个后置相机（" + rearIds +
                "），少于三后置镜头所需；系统隐藏相机不属于第三方 App 可用范围，三后置并发在本 App 内不可实现。"
        }
        if (!permissionGranted) {
            return "可见 " + rearIds.size + " 个后置相机，但相机权限未授予，无法实际探测三摄并发；" +
                "声明层证据见 concurrent_sets_declared。"
        }
        return when (threeRearPossible) {
            true -> "已实际同时 open 三个后置相机（" + rearIds.take(3) + "），三后置并发在本机 App 侧可用。"
            false -> "三后置相机同时 open 失败（见并发 open 探测记录），三后置并发在本机不可用。"
            null -> "三后置并发证据不足：系统未声明包含三个后置相机的可并发集合，且实测未能同时打开，不能宣称支持。"
        }
    }

    private fun cameraManager(context: Context): CameraManager? = try {
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    } catch (t: Throwable) {
        Logx.w(TAG, "CameraManager 获取失败", t)
        null
    }

    private fun readCamera(manager: CameraManager, id: String): LogicalCameraInfo? {
        val c = manager.getCameraCharacteristics(id) ?: return null
        val caps: IntArray = safe("caps") { c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) } ?: intArrayOf()
        val facing = when (safe("facing") { c.get(CameraCharacteristics.LENS_FACING) }) {
            CameraMetadata.LENS_FACING_BACK -> "back"
            CameraMetadata.LENS_FACING_FRONT -> "front"
            CameraMetadata.LENS_FACING_EXTERNAL -> "external"
            else -> "unknown"
        }
        val level = when (safe("level") { c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) }) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }
        val physicalIds: List<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                c.physicalCameraIds.toList().sorted()
            } catch (t: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val focal = safe("focal") { c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) }
            ?.filter { it.isFinite() } ?: emptyList()
        val active = safe("activeArray") { c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) }
        val map = safe("streamMap") { c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) }
        val yuv = maxSizeFor(map, ImageFormat.YUV_420_888)
        val jpeg = maxSizeFor(map, ImageFormat.JPEG)
        val raw = maxSizeFor(map, ImageFormat.RAW_SENSOR)
        return LogicalCameraInfo(
            cameraId = id,
            lensFacing = facing,
            hardwareLevel = level,
            physicalCameraIds = physicalIds,
            logicalMultiCameraDeclared = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA),
            focalLengthsMm = focal,
            activeArrayWidth = active?.width() ?: 0,
            activeArrayHeight = active?.height() ?: 0,
            sensorOrientationDeg = safe("orientation") { c.get(CameraCharacteristics.SENSOR_ORIENTATION) } ?: 0,
            supportsRaw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW),
            supportsManualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
            maxYuvWidth = yuv?.width ?: 0,
            maxYuvHeight = yuv?.height ?: 0,
            maxJpegWidth = jpeg?.width ?: 0,
            maxJpegHeight = jpeg?.height ?: 0,
            maxRawWidth = raw?.width ?: 0,
            maxRawHeight = raw?.height ?: 0,
        )
    }

    /** API 30+ 的声明可并发集合；低版本/不支持时返回空表（调用方在 notes 中如实说明）。 */
    private fun declaredConcurrentSets(manager: CameraManager): List<DeclaredConcurrentSet> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            manager.concurrentCameraIds
                .map { ids -> DeclaredConcurrentSet(ids.toList().sorted()) }
                .filter { it.cameraIds.size >= 2 }
                .sortedBy { it.cameraIds.joinToString(",") }
        } catch (t: Throwable) {
            Logx.w(TAG, "getConcurrentCameraIds failed", t)
            emptyList()
        }
    }

    private fun perSessionLimits(manager: CameraManager, id: String): List<PerSessionLimit> {
        val c = manager.getCameraCharacteristics(id) ?: return emptyList()
        val map = safe("streamMap") { c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) } ?: return emptyList()
        val out = ArrayList<PerSessionLimit>()
        for (format in intArrayOf(ImageFormat.JPEG, ImageFormat.YUV_420_888, ImageFormat.RAW_SENSOR)) {
            val size = maxSizeFor(map, format) ?: continue
            val duration: Long? = try {
                val d = map.getOutputMinFrameDuration(format, size)
                if (d > 0L) d else null
            } catch (t: Throwable) {
                null
            }
            val highSpeed = try {
                map.highSpeedVideoSizes?.mapNotNull { hs ->
                    val ranges = map.getHighSpeedVideoFpsRangesFor(hs) ?: return@mapNotNull null
                    hs.width.toString() + "x" + hs.height + "@" + ranges.joinToString(",") { r ->
                        r.lower.toString() + "-" + r.upper + "fps"
                    }
                }?.take(6) ?: emptyList()
            } catch (t: Throwable) {
                emptyList()
            }
            out.add(
                PerSessionLimit(
                    cameraId = id,
                    format = CameraCatalog.formatName(format),
                    maxWidth = size.width,
                    maxHeight = size.height,
                    minFrameDurationNsAtMaxSize = duration,
                    maxFpsAtMaxSize = if (duration != null && duration > 0L) 1_000_000_000.0 / duration else null,
                    highSpeedConfigs = highSpeed,
                )
            )
        }
        return out
    }

    private fun maxSizeFor(map: StreamConfigurationMap?, format: Int): Size? {
        if (map == null) return null
        return try {
            val all = ArrayList<Size>()
            map.getOutputSizes(format)?.let { all.addAll(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                map.getHighResolutionOutputSizes(format)?.let { all.addAll(it) }
            }
            all.filter { it.width > 0 && it.height > 0 }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
        } catch (t: Throwable) {
            null
        }
    }

    private fun probeCandidates(
        cameras: List<LogicalCameraInfo>,
        declared: List<DeclaredConcurrentSet>,
        ids: List<String>,
    ): List<List<String>> {
        val visible = ids.toSet()
        val candidates = LinkedHashSet<List<String>>()
        for (set in declared) {
            if (set.cameraIds.size >= 2 && set.cameraIds.all { it in visible }) {
                candidates.add(set.cameraIds.sorted())
            }
        }
        val rear = cameras.filter { it.lensFacing == "back" }.map { it.cameraId }
        if (rear.size >= 3) {
            candidates.add(rear.take(3))
        } else if (rear.size == 2) {
            candidates.add(rear)
        }
        if (candidates.isEmpty()) {
            val pair = ids.take(2)
            if (pair.size == 2) candidates.add(pair)
        }
        return candidates.take(4).toList()
    }

    /** 真实并发 open：同时发起 openCamera，等待全部打开或超时，然后关闭；失败原因如实记录。
     * 调用方已显式传入 cameraPermissionGranted 并在未授权时跳过本探测；此外对 SecurityException 做了捕获。 */
    @SuppressLint("MissingPermission")
    private fun probeOpen(
        manager: CameraManager,
        cameraIds: List<String>,
        timeoutMs: Long,
    ): ConcurrentOpenAttempt {
        val requested = cameraIds.sorted()
        val start = SystemClock.elapsedRealtime()
        val thread = HandlerThread("camera-concurrency-probe")
        thread.start()
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(requested.size)
        val opened = Collections.synchronizedList(ArrayList<CameraDevice>())
        val failures = LinkedHashMap<String, String>()
        try {
            for (id in requested) {
                try {
                    manager.openCamera(id, object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            opened.add(camera)
                            latch.countDown()
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            failures[id] = "DISCONNECTED"
                            try { camera.close() } catch (t: Throwable) { }
                            latch.countDown()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            failures[id] = "ERROR_" + errorName(error)
                            try { camera.close() } catch (t: Throwable) { }
                            latch.countDown()
                        }
                    }, handler)
                } catch (t: Throwable) {
                    failures[id] = t.javaClass.simpleName + (t.message?.let { m -> ": " + m } ?: "")
                    latch.countDown()
                }
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Logx.w(TAG, "probeOpen failed", t)
        } finally {
            val openedIds = opened.map { it.id }.sorted()
            for (id in requested) {
                if (id !in openedIds && !failures.containsKey(id)) failures[id] = "TIMEOUT_OR_UNKNOWN"
            }
            for (device in opened) {
                try { device.close() } catch (t: Throwable) { }
            }
            handler.postDelayed({ thread.quitSafely() }, 150L)
        }
        val elapsed = SystemClock.elapsedRealtime() - start
        return ConcurrentOpenAttempt(
            requestedCameraIds = requested,
            openedCameraIds = opened.map { it.id }.sorted(),
            failures = failures,
            allOpened = failures.isEmpty() && opened.size == requested.size,
            elapsedMs = elapsed,
        )
    }

    private fun errorName(error: Int): String = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "CAMERA_IN_USE"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "CAMERA_DISABLED"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "CAMERA_DEVICE"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "CAMERA_SERVICE"
        else -> "CODE_" + error
    }

    private inline fun <T> safe(label: String, block: () -> T?): T? = try {
        block()
    } catch (t: Throwable) {
        Logx.w(TAG, "读取 " + label + " 失败", t)
        null
    }

    /** 把审计报告写到 App 私有外部目录 exports/ 下，返回文件路径（不联网）。 */
    fun writeReportFile(context: Context, report: MultiCameraAuditReport): File? = try {
        val root = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(root, "exports")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "multi_camera_audit_" + report.generatedAtUtcMillis + ".json")
        file.writeText(report.toJson().toJsonString(), Charsets.UTF_8)
        file
    } catch (t: Throwable) {
        Logx.w(TAG, "写出审计报告失败", t)
        null
    }
}
