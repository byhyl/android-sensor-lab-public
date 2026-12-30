package com.sensorlab.android.debug

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.util.Log
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.calibration.CaptureBoardSpec
import com.sensorlab.android.calibration.CaptureSessionRequest
import com.sensorlab.android.calibration.CaptureStartResult
import com.sensorlab.android.calibration.CaptureTriggerResult
import com.sensorlab.android.calibration.CalibrationCaptureController
import com.sensorlab.android.calibration.ManualCaptureSettings
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.util.JsonValue
import com.sensorlab.android.sensor.camera.CameraCatalog
import com.sensorlab.android.sensor.camera.MultiCameraAudit
import com.sensorlab.android.sensor.camera.ProCaptureController
import com.sensorlab.android.sensor.camera.ProCaptureController.FocusMode
import com.sensorlab.android.sensor.camera.ProCaptureController.ProFormat
import java.io.File

/**
 * DEBUG ONLY adb harness for Phase 2 (V1.1) real-device acceptance.
 *
 * Invoked from [AcceptanceReceiver]; every result is logged with tag [TAG] and mirrored into
 * <external files>/acceptance/ so it can be pulled with adb. The harness only *triggers* the
 * production controllers and records their real output; it never fabricates capability results.
 */
object Phase2Acceptance {

    const val TAG = "SensorLabTest"

    fun multiCameraAudit(app: SensorLabApplication) {
        val started = System.currentTimeMillis()
        val report = MultiCameraAudit.audit(
            context = app,
            cameraPermissionGranted = Permissions.hasCamera(app),
            probeConcurrentOpen = true,
            perProbeTimeoutMs = 2500L,
        )
        val json = report.toJson().toJsonString(pretty = true)
        val file = File(acceptanceDir(app), "multi_camera_audit.json")
        file.writeText(json, Charsets.UTF_8)
        log("MULTI_CAM_VERDICT " + report.verdict)
        log("MULTI_CAM_SUMMARY rear=${report.rearCameraCount} threeRearPossible=${report.threeRearConcurrentPossible} " +
            "visible=${report.appVisibleCameraIds} declaredSets=${report.concurrentSetsDeclared.size} " +
            "permission=${Permissions.hasCamera(app)} elapsedMs=${System.currentTimeMillis() - started}")
        for (c in report.cameras) {
            log("MULTI_CAM_CAMERA id=${c.cameraId} facing=${c.lensFacing} level=${c.hardwareLevel} " +
                "physical=${c.physicalCameraIds} logicalMulti=${c.logicalMultiCameraDeclared} " +
                "raw=${c.supportsRaw} manual=${c.supportsManualSensor} " +
                "maxYuv=${c.maxYuvWidth}x${c.maxYuvHeight} maxRaw=${c.maxRawWidth}x${c.maxRawHeight} " +
                "focalMm=${c.focalLengthsMm}")
        }
        for (s in report.concurrentSetsDeclared) log("MULTI_CAM_SET ids=${s.cameraIds}")
        for (a in report.concurrentOpenAttempts) {
            log("MULTI_CAM_ATTEMPT req=${a.requestedCameraIds} opened=${a.openedCameraIds} " +
                "failures=${a.failures} allOpened=${a.allOpened} elapsedMs=${a.elapsedMs}")
        }
        for (l in report.perSessionLimits) {
            log("MULTI_CAM_LIMIT camera=${l.cameraId} format=${l.format} max=${l.maxWidth}x${l.maxHeight} " +
                "minFrameDurationNs=${l.minFrameDurationNsAtMaxSize} maxFpsAtMax=${l.maxFpsAtMaxSize} " +
                "highSpeed=${l.highSpeedConfigs}")
        }
        for (e in report.evidence) log("MULTI_CAM_EVIDENCE $e")
        for (n in report.notes) log("MULTI_CAM_NOTE $n")
        log("MULTI_CAM_FILE ${file.absolutePath} bytes=${json.length}")
    }

    fun proCapture(app: SensorLabApplication, intent: Intent) {
        if (!Permissions.hasCamera(app)) {
            log("PRO_CAPTURE_FAILED missing CAMERA permission")
            return
        }
        val requestedId = intent.getStringExtra("camera_id")
        val cameraId = requestedId ?: defaultBackCameraId(app) ?: cameraIds(app).firstOrNull()
        if (cameraId == null) {
            log("PRO_CAPTURE_FAILED no camera")
            return
        }
        val iso = intent.getIntExtra("iso", 0).takeIf { it > 0 }
        val exposureNs = intent.getLongExtra("exposure_ns", 0L).takeIf { it > 0L }
        val mfDiopters = intent.getFloatExtra("mf_diopters", -1f).takeIf { it >= 0f }
        val zoom = intent.getFloatExtra("zoom", 1f).coerceAtLeast(1f)
        val formatNames = intent.getStringExtra("formats") ?: "yuv,raw,jpeg"
        val wanted = if (formatNames.trim().equals("all", ignoreCase = true)) {
            ProFormat.entries.toList()
        } else {
            formatNames.split(",").mapNotNull { name ->
                val key = name.trim()
                ProFormat.entries.firstOrNull {
                    it.name.equals(key, ignoreCase = true) || it.formatName.equals(key, ignoreCase = true)
                }
            }
        }
        val manual = ProCaptureController.ManualSettings(
            exposureTimeNs = exposureNs,
            iso = iso,
            focusMode = if (mfDiopters != null) FocusMode.MANUAL else FocusMode.AUTO,
            focusDistanceDiopters = mfDiopters,
            aeLock = true,
            afLock = mfDiopters != null,
            zoom = zoom,
        )
        val controller = ProCaptureController(app)
        val results = ArrayList<JsonValue>()
        try {
            val caps = controller.probe(cameraId)
            if (caps == null) {
                log("PRO_CAPTURE_FAILED probe failed cameraId=$cameraId error=${controller.lastError()}")
                return
            }
            log("PRO_CAPTURE_CAPS camera=${caps.cameraId} facing=${caps.lensFacing} level=${caps.hardwareLevel} " +
                "raw=${caps.manual.rawAvailable} manualSensor=${caps.manual.supportsManualSensor} " +
                "manualPost=${caps.manual.supportsManualPostProcessing} ts=${caps.timestampSource} " +
                "yuvFull=${caps.fullSizeFor(ProFormat.YUV)} rawFull=${caps.fullSizeFor(ProFormat.RAW)} " +
                "jpegFull=${caps.fullSizeFor(ProFormat.JPEG)}")
            log("PRO_CAPTURE_DEGRADE ${caps.manual.degradationNotes()}")
            val clamped = controller.clampManual(manual, caps)
            log("PRO_CAPTURE_MANUAL_REQUEST ${manual}")
            log("PRO_CAPTURE_MANUAL_CLAMPED ${clamped.settings} notes=${clamped.notes}")
            val openError = controller.open(cameraId)
            if (openError != null) {
                log("PRO_CAPTURE_OPEN_FAILED cameraId=$cameraId error=$openError")
                return
            }
            val root = ProCaptureController.defaultOutputRoot(app)
            for (format in wanted) {
                if (!caps.supports(format)) {
                    log("PRO_CAPTURE_SKIP format=${format.formatName} reason=unsupported")
                    results.add(captureJson(format, false, null, "unsupported"))
                    continue
                }
                val result = controller.captureBlocking(format, clamped.settings, root)
                if (result == null) {
                    log("PRO_CAPTURE_FAIL format=${format.formatName} error=${controller.lastError()}")
                    results.add(captureJson(format, false, null, controller.lastError()))
                } else {
                    log("PRO_CAPTURE_OK format=${format.formatName} file=${result.imageFile.absolutePath} " +
                        "bytes=${result.imageFile.length()} sidecar=${result.sidecarFile.absolutePath}")
                    log("PRO_CAPTURE_RECORD " + result.record.summaryZh())
                    results.add(captureJson(format, true, result.imageFile.absolutePath, null))
                }
                Thread.sleep(400)
            }
        } catch (t: Throwable) {
            log("PRO_CAPTURE_FAILED ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            controller.close()
        }
        val summary = JsonValue.obj(
            "camera_id" to JsonValue.of(cameraId),
            "manual_requested" to JsonValue.of(manual.toString()),
            "results" to JsonValue.arr(results),
        )
        val file = File(acceptanceDir(app), "pro_capture_summary.json")
        file.writeText(summary.toJsonString(pretty = true), Charsets.UTF_8)
        log("PRO_CAPTURE_SUMMARY_FILE ${file.absolutePath}")
    }

    fun calibCapture(app: SensorLabApplication, intent: Intent) {
        if (!Permissions.hasCamera(app)) {
            log("CALIB_FAILED missing CAMERA permission")
            return
        }
        val controller = CalibrationCaptureController(app)
        val summaryLines = ArrayList<String>()
        try {
            val cameras = controller.listCameras()
            for (c in cameras) {
                log("CALIB_CAMERA id=${c.cameraId} facing=${c.lensFacing} size=${c.captureSizeText} " +
                    "manualSensor=${c.supportsManualSensor} afAvailable=${c.afAvailable} aeAvailable=${c.aeAvailable}")
            }
            if (cameras.isEmpty()) {
                log("CALIB_FAILED no cameras")
                return
            }
            val requestedId = intent.getStringExtra("camera_id")
            val option = cameras.firstOrNull { it.cameraId == requestedId }
                ?: cameras.firstOrNull { it.lensFacing == "back" }
                ?: cameras.first()
            val frames = intent.getIntExtra("frames", 3).coerceIn(1, 30)
            val cols = intent.getIntExtra("cols", 9).coerceIn(3, 20)
            val rows = intent.getIntExtra("rows", 6).coerceIn(3, 20)
            val squareMm = intent.getIntExtra("square_mm", 25).takeIf { it > 0 }?.toDouble() ?: 25.0
            val iso = intent.getIntExtra("iso", 0).takeIf { it > 0 }
            val exposureNs = intent.getLongExtra("exposure_ns", 0L).takeIf { it > 0L }
            val manual = ManualCaptureSettings(
                exposureNs = exposureNs,
                iso = iso,
                lockAe = true,
                triggerAfOnce = true,
            )
            val request = CaptureSessionRequest(
                cameraId = option.cameraId,
                board = CaptureBoardSpec(cols = cols, rows = rows, squareSizeMm = squareMm, note = "adb calib capture acceptance"),
                manual = manual,
            )
            when (val start = controller.startSession(request)) {
                is CaptureStartResult.Failed -> {
                    log("CALIB_START_FAILED ${start.messageZh}")
                    return
                }
                CaptureStartResult.Started -> log("CALIB_STARTED camera=${option.cameraId} board=${cols}x${rows} squareMm=$squareMm frames=$frames")
            }
            var lastCount = controller.snapshot().imageCount
            for (i in 1..frames) {
                Thread.sleep(800)
                val trigger = controller.captureFrame()
                if (trigger is CaptureTriggerResult.Rejected) {
                    log("CALIB_FRAME_REJECTED index=$i reason=${trigger.messageZh}")
                    continue
                }
                val deadline = System.currentTimeMillis() + 20_000L
                var state = controller.snapshot()
                while (System.currentTimeMillis() < deadline && state.imageCount <= lastCount) {
                    Thread.sleep(250)
                    state = controller.snapshot()
                }
                if (state.imageCount > lastCount) {
                    val frame = state.frames.lastOrNull()
                    log("CALIB_FRAME index=$i count=${state.imageCount} file=${frame?.file} " +
                        "size=${frame?.width}x${frame?.height} exposureNs=${frame?.exposureNs} iso=${frame?.iso} " +
                        "focus=${frame?.focusMode} focusDiopters=${frame?.focusDistanceDiopters} imuIndex=${frame?.imuSampleIndex}")
                    lastCount = state.imageCount
                } else {
                    log("CALIB_FRAME_TIMEOUT index=$i imageCount=${state.imageCount} lastError=${state.lastError}")
                }
            }
            val stopMessage = controller.stopSession()
            val end = controller.snapshot()
            log("CALIB_DONE datasetId=${end.datasetId} datasetPath=${end.datasetPath} images=${end.imageCount} " +
                "imuAvailable=${end.imuAvailable} imuSamples=${end.imuSampleCount} " +
                "gnssAvailable=${end.gnssAvailable} gnssFix=${end.hasGnssFix} gnssFixCount=${end.gnssFixCount} " +
                "rotationRad=${end.accumulatedRotationRad} warnings=${end.warnings} stop=${stopMessage}")
            summaryLines.add("datasetId=${end.datasetId}")
            summaryLines.add("datasetPath=${end.datasetPath}")
            summaryLines.add("imageCount=${end.imageCount}")
            summaryLines.add("imuAvailable=${end.imuAvailable} imuSamples=${end.imuSampleCount}")
            summaryLines.add("gnssAvailable=${end.gnssAvailable} gnssFix=${end.hasGnssFix}")
            summaryLines.add("warnings=${end.warnings}")
        } catch (t: Throwable) {
            log("CALIB_FAILED ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            controller.dispose()
        }
        val file = File(acceptanceDir(app), "calib_capture_summary.txt")
        file.writeText(summaryLines.joinToString("\n"), Charsets.UTF_8)
        log("CALIB_SUMMARY_FILE ${file.absolutePath}")
    }

    private fun captureJson(format: ProFormat, success: Boolean, path: String?, error: String?): JsonValue = JsonValue.obj(
        "format" to JsonValue.of(format.formatName),
        "success" to JsonValue.of(success),
        "file" to JsonValue.of(path),
        "error" to JsonValue.of(error),
    )

    private fun cameraIds(context: Context): List<String> = try {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        manager.cameraIdList.toList()
    } catch (t: Throwable) {
        log("cameraIds failed: ${t.message}")
        emptyList()
    }

    private fun defaultBackCameraId(context: Context): String? =
        cameraIds(context).firstOrNull { id -> try { CameraCatalog.isBackFacing(context, id) } catch (t: Throwable) { false } }

    private fun acceptanceDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "acceptance")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun log(message: String) {
        Log.i(TAG, message)
    }
}
