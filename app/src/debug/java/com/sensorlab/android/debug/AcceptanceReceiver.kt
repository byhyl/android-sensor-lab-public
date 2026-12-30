package com.sensorlab.android.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sensorlab.android.BuildConfig
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.account.AccountManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import com.sensorlab.android.core.capability.DeviceInfoProvider
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.core.model.RecordingState
import com.sensorlab.android.core.storage.SessionExporter
import com.sensorlab.android.core.storage.SessionRepository
import com.sensorlab.android.inspector.HardwareInspector
import com.sensorlab.android.quality.QualityAnalyzer
import java.io.File
import java.util.concurrent.Executors

/**
 * DEBUG ONLY adb driven acceptance harness.
 *
 * Usage (debug APK only):
 *   adb shell am broadcast -a com.sensorlab.android.debug.START_RECORD \
 *       --ei duration_sec 60 --es imu_channels accel,accel_uncal,gyro,gyro_uncal \
 *       --ei rate_hz 100 --es env_channels light --ez camera true --ez gnss true
 *   adb shell am broadcast -a com.sensorlab.android.debug.STOP_RECORD
 *   adb shell am broadcast -a com.sensorlab.android.debug.DUMP_STATUS
 *   adb shell am broadcast -a com.sensorlab.android.debug.HARDWARE_REPORT
 *   adb shell am broadcast -a com.sensorlab.android.debug.EXPORT_LAST
 *
 * All results are logged with the "SensorLabTest" tag and mirrored into
 *  <app external files>/acceptance/  (json and txt files) so they can be pulled with adb.
 */
class AcceptanceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext as SensorLabApplication
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                when (action) {
                    ACTION_START_RECORD -> handleStart(app, intent)
                    ACTION_STOP_RECORD -> handleStop(app)
                    ACTION_DUMP_STATUS -> handleDumpStatus(app)
                    ACTION_HARDWARE_REPORT -> handleHardwareReport(app)
                    ACTION_EXPORT_LAST -> handleExportLast(app)
                    ACTION_SENSOR_PROBE -> handleSensorProbe(app)
                    ACTION_MULTI_CAMERA_AUDIT -> Phase2Acceptance.multiCameraAudit(app)
                    ACTION_PRO_CAPTURE -> Phase2Acceptance.proCapture(app, intent)
                    ACTION_CALIB_CAPTURE -> Phase2Acceptance.calibCapture(app, intent)
                    ACTION_ACCOUNT_SMOKE -> handleAccountSmoke(app, intent)
                    else -> log("UNKNOWN_ACTION $action")
                }
            } catch (t: Throwable) {
                log("ACTION_FAILED action=$action error=${t.javaClass.simpleName}: ${t.message}")
                t.stackTrace.take(6).forEach { log("  at $it") }
            } finally {
                executor.shutdown()
            }
        }
    }

    private fun handleStart(app: SensorLabApplication, intent: Intent) {
        val durationSec = intent.getIntExtra("duration_sec", 0)
        val imuChannels = csvExtra(intent, "imu_channels")
        val envChannels = csvExtra(intent, "env_channels")
        val rateHz = intent.getIntExtra("rate_hz", 100)
        val camera = intent.getBooleanExtra("camera", false)
        val gnss = intent.getBooleanExtra("gnss", false)
        // adb "am broadcast --ei" stores an Int extra, so accept both Int and Long.
        val cameraPeriodMs = intent.getIntExtra("camera_period_ms", 0).toLong().takeIf { it > 0L }
            ?: intent.getLongExtra("camera_period_ms", 1000L)
        val cameraId = intent.getStringExtra("camera_id")
        val label = intent.getStringExtra("label") ?: "adb"
        log("START_REQUEST duration=$durationSec imu=$imuChannels env=$envChannels rate=$rateHz camera=$camera gnss=$gnss")
        val config = RecordingConfig(
            label = label,
            imuChannels = imuChannels,
            imuRequestedRateHz = rateHz,
            environmentChannels = envChannels,
            environmentRequestedRateHz = 10,
            enableGnss = gnss,
            gnssMinIntervalMs = 1000L,
            enableGnssMeasurements = true,
            enableNmea = true,
            enableCamera = camera,
            cameraId = cameraId,
            cameraJpegPeriodMs = cameraPeriodMs,
            maxDurationSec = if (durationSec > 0) durationSec else null,
        )
        val outcome = app.recordingEngine.start(config)
        log("START_RESULT started=${outcome.started} session=${outcome.sessionId} message=${outcome.message} warnings=${outcome.warnings}")
        writeAcceptance(app, "start_result.txt", outcome.toString())
    }

    private fun handleStop(app: SensorLabApplication) {
        log("STOP_REQUEST")
        val outcome = app.recordingEngine.stop()
        log("STOP_RESULT stopped=${outcome.stopped} session=${outcome.sessionId} quality=${outcome.qualityReportGenerated} message=${outcome.message}")
        writeAcceptance(app, "stop_result.txt", outcome.toString())
    }

    private fun handleDumpStatus(app: SensorLabApplication) {
        val status = app.recordingEngine.status.value
        val sb = StringBuilder()
        sb.appendLine("state=${status.state}")
        sb.appendLine("session=${status.sessionId}")
        sb.appendLine("dir=${status.sessionDir}")
        sb.appendLine("elapsed_sec=${status.elapsedSeconds}")
        sb.appendLine("written=${status.totalWritten} offered=${status.totalOffered} dropped=${status.totalDropped}")
        sb.appendLine("queue=${status.queueDepth}/${status.queueCapacity}")
        sb.appendLine("bytes=${status.bytesWritten} rate=${status.writeRateBytesPerSec}")
        sb.appendLine("storage_free=${status.storageFreeBytes} total=${status.storageTotalBytes}")
        sb.appendLine("warning=${status.warningMessage}")
        sb.appendLine("error=${status.errorMessage}")
        for (c in status.counters) {
            sb.appendLine("counter ${c.modality.name} ${c.channelKey} offered=${c.offered} written=${c.written} dropped=${c.droppedQueueFull} errors=${c.writeErrors}")
        }
        val text = sb.toString()
        log("STATUS_BEGIN\n$text STATUS_END")
        writeAcceptance(app, "status.txt", text)
        if (status.state == RecordingState.IDLE || status.state == RecordingState.COMPLETED) {
            val sessions = SessionRepository.listSessions(app)
            log("SESSIONS count=${sessions.size}")
            for (s in sessions.take(5)) log("SESSION ${s.sessionId} rows=${s.totalRows} bytes=${s.totalBytes} clean=${s.completedCleanly} duration=${s.durationSeconds}")
        }
    }

    private fun handleHardwareReport(app: SensorLabApplication) {
        val start = System.currentTimeMillis()
        val report = HardwareInspector.inspect(app, probeSensors = true, probeTimeoutMs = 1200L)
        val json = report.toJson().toJsonString()
        val file = File(acceptanceDir(app), "hardware_report.json")
        file.writeText(json, Charsets.UTF_8)
        log("HARDWARE_REPORT sensors=${report.sensors.size} cameras=${report.camera.cameras.size} gnssAudit=${report.gnss.gpsProviderPresent} elapsedMs=${System.currentTimeMillis() - start} file=${file.absolutePath} bytes=${json.length}")
        for (s in report.sensors) {
            log("SENSOR channel=${s.descriptor.channelKey} type=${s.descriptor.type} name=${s.descriptor.name} mode=${s.descriptor.reportingMode} evidence=${s.evidence} reg=${s.registered} samples=${s.samplesReceived} observedHz=${s.observedRateHz} declaredHz=${s.descriptor.declaredMaxRateHz}")
        }
        log("DEVICE ${report.device.manufacturer}/${report.device.brand}/${report.device.model} api=${report.device.sdkInt} abi=${report.device.primaryAbi}")
        log("PERMISSIONS camera=${report.permissions.camera} fineLocation=${report.permissions.fineLocation} highRate=${report.permissions.highSamplingRateSensorsGranted}")
        for (cam in report.camera.cameras) {
            log("CAMERA id=${cam.cameraId} facing=${cam.lensFacing} level=${cam.hardwareLevel} raw=${cam.supportsRaw} ts=${cam.timestampSource} tsKnown=${cam.timestampSourceKnown}")
        }
    }

    private fun handleSensorProbe(app: SensorLabApplication) {
        val descriptors = SensorCatalog.enumerate(app)
        log("SENSOR_ENUM count=${descriptors.size}")
        for (d in descriptors) {
            log("SENSOR_TYPE ${d.type} ${d.channelKey} name=${d.name} vendor=${d.vendor} mode=${d.reportingMode} minDelayUs=${d.minDelayUs} declaredHz=${d.declaredMaxRateHz} unit=${d.unit} vendorCustom=${d.isVendorCustomType} range=${d.maxRange} res=${d.resolution} fifoMax=${d.fifoMaxEventCount} wakeUp=${d.isWakeUpSensor}")
        }
        val device = DeviceInfoProvider.collect(app)
        log("DEVICE_INFO model=${device.model} soc=${device.socManufacturer}/${device.socModel} ram=${device.totalRamBytes} storage=${device.totalStorageBytes}")
        log("PERMISSION camera=${Permissions.hasCamera(app)} fine=${Permissions.hasFineLocation(app)} highRate=${Permissions.hasHighSamplingRate(app)}")
    }

    private fun handleExportLast(app: SensorLabApplication) {
        val sessions = SessionRepository.listSessions(app)
        val last = sessions.firstOrNull()
        if (last == null) {
            log("EXPORT_FAILED no sessions")
            return
        }
        val dir = File(last.directory)
        val target = File(acceptanceDir(app), "${last.sessionId}.zip")
        if (target.exists()) target.delete()
        val uri = android.net.Uri.fromFile(target)
        val result = SessionExporter.exportToUri(app, dir, uri)
        log("EXPORT_RESULT session=${last.sessionId} success=${result.success} entries=${result.entries} bytes=${result.bytes} file=${target.absolutePath} size=${if (target.exists()) target.length() else -1} message=${result.message}")
        // Also run the offline quality analyzer explicitly so the report can be inspected.
        val report = QualityAnalyzer.analyze(dir)
        QualityAnalyzer.writeReport(dir, report)
        log("QUALITY channels=${report.channelQuality.size} events=${report.integrityEvents} qualityFile=${File(dir, "quality/quality_report.json").absolutePath}")
    }

    /**
     * DEBUG ONLY account smoke test (no credentials are stored in the APK; adb passes them):
     *
     *   adb shell am broadcast -a com.sensorlab.android.debug.ACCOUNT_SMOKE \
     *       --es mode login --es email <account-email> --es password <account-password>
     *   adb shell am broadcast -a com.sensorlab.android.debug.ACCOUNT_SMOKE --es mode validate
     *   adb shell am broadcast -a com.sensorlab.android.debug.ACCOUNT_SMOKE --es mode state
     *
     * Modes: state | login | register | validate | refresh | me | devices | logout.
     * Offline edition logs account_enabled=false and must never open a socket.
     */
    private fun handleAccountSmoke(app: SensorLabApplication, intent: Intent) {
        val mode = (intent.getStringExtra("mode") ?: "state").lowercase()
        val email = intent.getStringExtra("email").orEmpty()
        val password = intent.getStringExtra("password").orEmpty()
        val displayName = intent.getStringExtra("display_name").orEmpty()
        val ctx = app.applicationContext
        log("ACCOUNT_SMOKE_BEGIN mode=$mode account_enabled=${BuildConfig.ACCOUNT_ENABLED} api_base=${BuildConfig.ACCOUNT_API_BASE} version=${BuildConfig.VERSION_NAME}")
        runCatching {
            runBlocking {
                AccountManager.start(ctx)
                AccountManager.restore(ctx)
                when (mode) {
                    "login" -> AccountManager.login(ctx, email, password)
                    "register" -> AccountManager.register(ctx, email, password, displayName, intent.getStringExtra("email_code").orEmpty())
                    "validate" -> AccountManager.validateLicense(ctx)
                    "refresh" -> AccountManager.refresh(ctx)
                    "me" -> AccountManager.refreshMe(ctx)
                    "devices" -> AccountManager.loadDevices(ctx)
                    "logout" -> AccountManager.logout(ctx)
                    else -> Unit
                }
            }
        }.onFailure { error ->
            log("ACCOUNT_SMOKE_FAILED mode=$mode error=${error.javaClass.simpleName}: ${error.message}")
        }
        val state = AccountManager.state
        val claims = state.claims
        val notice = state.notice
        val summary = JSONObject()
            .put("mode", mode)
            .put("account_enabled", BuildConfig.ACCOUNT_ENABLED)
            .put("api_base", BuildConfig.ACCOUNT_API_BASE)
            .put("signed_in", state.signedIn)
            .put("email", state.user?.email ?: JSONObject.NULL)
            .put("display_name", state.user?.displayName ?: JSONObject.NULL)
            .put("plan", state.plan ?: JSONObject.NULL)
            .put("licensed", state.licensed)
            .put("claims_verified", claims != null)
            .put("claims_expires_at", claims?.expiresAt ?: 0L)
            .put("claims_platform", claims?.platform ?: JSONObject.NULL)
            .put("claims_device_id", claims?.deviceId ?: JSONObject.NULL)
            .put("entitlement_source", state.entitlementSource ?: JSONObject.NULL)
            .put("entitlement_error", state.entitlementError ?: JSONObject.NULL)
            .put("device_id", state.deviceId ?: JSONObject.NULL)
            .put("device_fingerprint", state.deviceFingerprint)
            .put("devices_count", state.devices.size)
            .put("notice", notice?.text ?: JSONObject.NULL)
            .put("notice_detail", notice?.detail ?: JSONObject.NULL)
            .put("busy", state.busy)
        val json = summary.toString(2)
        writeAcceptance(app, "account_state.json", json)
        log("ACCOUNT_SMOKE_RESULT $json")
    }

    private fun acceptanceDir(app: Context): File {
        val base = app.getExternalFilesDir(null) ?: app.filesDir
        val dir = File(base, "acceptance")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun writeAcceptance(app: Context, name: String, content: String) {
        runCatching { File(acceptanceDir(app), name).writeText(content, Charsets.UTF_8) }
    }

    private fun csvExtra(intent: Intent, key: String): List<String> {
        val raw = intent.getStringExtra(key) ?: return emptyList()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun log(message: String) {
        Log.i(TAG, message)
    }

    companion object {
        const val TAG = "SensorLabTest"
        const val ACTION_START_RECORD = "com.sensorlab.android.debug.START_RECORD"
        const val ACTION_STOP_RECORD = "com.sensorlab.android.debug.STOP_RECORD"
        const val ACTION_DUMP_STATUS = "com.sensorlab.android.debug.DUMP_STATUS"
        const val ACTION_HARDWARE_REPORT = "com.sensorlab.android.debug.HARDWARE_REPORT"
        const val ACTION_EXPORT_LAST = "com.sensorlab.android.debug.EXPORT_LAST"
        const val ACTION_SENSOR_PROBE = "com.sensorlab.android.debug.SENSOR_PROBE"
        const val ACTION_MULTI_CAMERA_AUDIT = "com.sensorlab.android.debug.MULTI_CAMERA_AUDIT"
        const val ACTION_PRO_CAPTURE = "com.sensorlab.android.debug.PRO_CAPTURE"
        const val ACTION_CALIB_CAPTURE = "com.sensorlab.android.debug.CALIB_CAPTURE"
        const val ACTION_ACCOUNT_SMOKE = "com.sensorlab.android.debug.ACCOUNT_SMOKE"
    }
}
