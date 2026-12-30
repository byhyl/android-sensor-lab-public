package com.sensorlab.android.transfer.lan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.sensorlab.android.BuildConfig
import com.sensorlab.android.R
import com.sensorlab.android.calibration.CalibStorage
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.ui.MainActivity
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * 局域网传输前台服务（仅 Online 版可用）。
 *
 * - 前台服务类型 dataSync（Android 14+ 需要 FOREGROUND_SERVICE_DATA_SYNC 权限与 manifest 声明）；
 * - 启动时生成 6 位一次性访问码，绑定 8787（冲突自动顺延），实际 IP/端口/访问码通过
 *   [LanServerStatus] 暴露给 UI，并显示在常驻通知里；
 * - 通知提供「停止」动作；App 任务被移除 / 服务销毁时一律停止监听（token 立即失效）；
 * - Offline 版 [BuildConfig.LAN_ENABLED] 为 false，本服务不会被启动，manifest 也没有网络/FGS 权限。
 */
class LanTransferService : Service() {

    companion object {
        private const val TAG = "LanTransferService"
        private const val CHANNEL_ID = "lan_transfer"
        private const val NOTIFICATION_ID = 0x4C41 // "LA"

        const val ACTION_START = "com.sensorlab.android.transfer.lan.action.START"
        const val ACTION_STOP = "com.sensorlab.android.transfer.lan.action.STOP"

        /** 当前发行版是否支持局域网传输（online=true / offline=false）。 */
        fun isEnabled(): Boolean = BuildConfig.LAN_ENABLED

        /**
         * 从 UI 启动服务；offline 版或启动异常时返回 false 并写入 [LanServerStatus.error]，
         * 不会创建任何网络对象。
         */
        fun start(context: Context): Boolean {
            if (!BuildConfig.LAN_ENABLED || !com.sensorlab.android.account.AccountManager.hasFeature("reports")) return false
            return try {
                val intent = Intent(context, LanTransferService::class.java).setAction(ACTION_START)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (t: Throwable) {
                Logx.e(TAG, "startForegroundService failed", t)
                LanServerStatus.markError("无法启动局域网服务：" + (t.message ?: t.javaClass.simpleName))
                false
            }
        }

        /** 请求停止服务（通知动作与 UI 共用）；服务会关闭监听并清空 token。 */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, LanTransferService::class.java))
            } catch (t: Throwable) {
                Logx.e(TAG, "stopService failed", t)
            }
        }

        /** 采样当前局域网 IPv4（Wi-Fi/热点优先）；找不到返回 null，不伪造地址。 */
        fun currentLanIp(): String? {
            val candidates = ArrayList<LanAddressCandidate>()
            try {
                for (networkInterface in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    try {
                        val up = networkInterface.isUp
                        val loopback = networkInterface.isLoopback
                        for (address in networkInterface.inetAddresses) {
                            if (address !is Inet4Address) continue
                            candidates.add(
                                LanAddressCandidate(
                                    interfaceName = networkInterface.name ?: "unknown",
                                    address = address.hostAddress ?: continue,
                                    up = up,
                                    loopback = loopback,
                                    ipv4 = true,
                                )
                            )
                        }
                    } catch (t: Throwable) {
                        // 某些接口在探测时可能抛异常：跳过该接口即可。
                    }
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "enumerate network interfaces failed", t)
            }
            return LanAddressPicker.choose(candidates)
        }
    }

    private val lock = Any()
    private var server: LanTransferServer? = null
    private var startThread: Thread? = null
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Logx.i(TAG, "stop requested from notification")
                stopEverything(stopSelf = true)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (!BuildConfig.LAN_ENABLED || !com.sensorlab.android.account.AccountManager.hasFeature("reports")) {
                    // 防御：offline 版即使被误启动也立即退出，不创建任何 server/socket。
                    Logx.w(TAG, "lane transfer is disabled in this edition, service will stop")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startLanServer()
            }
            else -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        Logx.i(TAG, "task removed, stopping LAN server")
        stopEverything(stopSelf = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopEverything(stopSelf = false)
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // startup / shutdown
    // ---------------------------------------------------------------------------------------------

    private fun startLanServer() {
        synchronized(lock) {
            if (stopping || server != null || startThread?.isAlive == true) return
        }
        LanServerStatus.markStarting()
        startForegroundCompat(buildNotification("局域网传输正在启动", "正在监听端口并扫描数据集…"))
        val thread = Thread({ runStartup() }, "sensorlab-lan-startup")
        thread.isDaemon = true
        synchronized(lock) {
            startThread = thread
        }
        thread.start()
    }

    private fun runStartup() {
        val token = LanToken.generate()
        val lanIp = currentLanIp()
        val deviceName = (Build.MANUFACTURER + " " + Build.MODEL).trim()
        val appVersion = BuildConfig.VERSION_NAME
        val sessionRoot = SessionStorage.rootDir(this)
        val calibrationRoot = if (com.sensorlab.android.account.AccountManager.hasFeature("calibration")) {
            CalibStorage.rootDir(this)
        } else null
        val newServer = LanTransferServer(
            token = token,
            deviceName = deviceName,
            appVersion = appVersion,
            sessionRoot = sessionRoot,
            calibrationRoot = calibrationRoot,
            onDatasetsScanned = { count -> LanServerStatus.updateDatasetCount(count) },
            log = { line -> Logx.i(TAG, line) },
            authorized = { com.sensorlab.android.account.AccountManager.hasFeature("reports") },
        )
        val started = try {
            newServer.start()
        } catch (t: Throwable) {
            Logx.e(TAG, "server start threw", t)
            LanTransferServer.StartResult(false, 0, t.message ?: t.javaClass.simpleName)
        }
        if (!started.started) {
            val message = "局域网服务启动失败：" + (started.error ?: "未知错误")
            Logx.w(TAG, message)
            LanServerStatus.markError(message)
            updateNotification("局域网服务启动失败", message)
            synchronized(lock) {
                startThread = null
            }
            stopEverything(stopSelf = true)
            return
        }
        val accepted = synchronized(lock) {
            if (stopping) {
                false
            } else {
                server = newServer
                true
            }
        }
        if (!accepted) {
            newServer.stop()
            synchronized(lock) { startThread = null }
            return
        }
        val datasetCount = try {
            LanDatasetScanner.scan(sessionRoot, calibrationRoot).size
        } catch (t: Throwable) {
            Logx.w(TAG, "initial dataset scan failed", t)
            0
        }
        // 扫描期间用户可能已经点了“停止”：此时不能再发布“运行中”状态。
        val stillRunning = synchronized(lock) { !stopping && server != null }
        if (!stillRunning) {
            Logx.i(TAG, "stopped during startup scan, not publishing running state")
            newServer.stop()
            return
        }
        LanServerStatus.markRunning(lanIp, started.port, token, datasetCount)
        val address = (lanIp ?: "未获取到 Wi-Fi IP") + ":" + started.port
        updateNotification("局域网传输服务运行中", "地址 " + address + " · 访问码 " + token + " · 数据集 " + datasetCount + " 个")
        Logx.i(TAG, "LAN server ready at " + address + " datasets=" + datasetCount)
        synchronized(lock) {
            startThread = null
        }
    }

    private fun stopEverything(stopSelf: Boolean) {
        val s = synchronized(lock) {
            stopping = true
            val current = server
            server = null
            current
        }
        try {
            s?.stop()
        } catch (t: Throwable) {
            Logx.w(TAG, "server stop failed", t)
        }
        val thread = synchronized(lock) {
            val current = startThread
            startThread = null
            current
        }
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(3_000L)
            } catch (t: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(lock) {
            stopping = false
        }
        LanServerStatus.markStopped()
        try {
            // minSdk 26：直接使用 API 24+ 的 int 版本，移除前台通知。
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            Logx.w(TAG, "stopForeground failed", t)
        }
        if (stopSelf) {
            stopSelf()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // notification
    // ---------------------------------------------------------------------------------------------

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "局域网传输",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "通过同一 Wi-Fi 将采集数据下载到 PC"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName) ?: Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LanTransferService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lan)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    // Offline never starts this service and intentionally omits the manifest permission.
    // Online checks the runtime grant before posting.
    @android.annotation.SuppressLint("NotificationPermission")
    private fun updateNotification(title: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(title, text))
        } catch (t: Throwable) {
            Logx.w(TAG, "update notification failed", t)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
