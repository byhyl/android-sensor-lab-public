package com.sensorlab.android.sensor.gnss

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssCapabilities
import android.location.GnssMeasurementsEvent
import android.location.GnssNavigationMessage
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.sensorlab.android.core.util.Logx

/**
 * 运行时 GNSS 能力与注册可用性探测（owner: GNSS 模块，审计与仓库共用）。
 *
 * 设计原则：
 *  - 只使用公开 API（GnssCapabilities 自 API 30 起、hasMeasurements/hasNavigationMessages 自 API 31 起）；
 *    低版本没有查询接口时返回 null，由调用方改用"注册探测"而不是猜。
 *  - 注册探测会真实注册并立刻注销回调，需要 ACCESS_FINE_LOCATION（由调用方保证已授权）。
 *  - 全部 try/catch，绝不抛出。
 */
internal object GnssProbes {

    private const val TAG = "GnssProbes"

    private fun mainHandler(): Handler = Handler(Looper.getMainLooper())

    /** 系统 GNSS 能力集合；API < 30 或异常时返回 null。 */
    fun capabilities(lm: LocationManager): GnssCapabilities? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            lm.gnssCapabilities
        } catch (t: Throwable) {
            Logx.w(TAG, "getGnssCapabilities failed", t)
            null
        }
    }

    /** 系统声明是否支持 GnssMeasurement 原始观测；无法查询返回 null。 */
    fun declaredMeasurements(lm: LocationManager): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            capabilities(lm)?.hasMeasurements()
        } catch (t: Throwable) {
            Logx.w(TAG, "hasMeasurements failed", t)
            null
        }
    }

    /** 系统声明是否支持导航电文；无法查询返回 null。 */
    fun declaredNavigationMessages(lm: LocationManager): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            capabilities(lm)?.hasNavigationMessages()
        } catch (t: Throwable) {
            Logx.w(TAG, "hasNavigationMessages failed", t)
            null
        }
    }

    /** 系统声明是否提供天线信息；无法查询返回 null。API 30 只有 deprecated 的 hasGnssAntennaInfo()。 */
    fun declaredAntennaInfo(lm: LocationManager): Boolean? {
        return try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> capabilities(lm)?.hasAntennaInfo()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> capabilities(lm)?.hasGnssAntennaInfo()
                else -> null
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "hasAntennaInfo failed", t)
            null
        }
    }

    /**
     * 真实注册一次 GnssMeasurementsEvent 回调来证明设备是否开放原始观测。
     * 需要 ACCESS_FINE_LOCATION：权限检查直接写在调用处的 if 条件里（lint MissingPermission 可见），
     * 并且整体 try/catch（含 SecurityException）。
     */
    fun probeMeasurements(context: Context, lm: LocationManager): Boolean {
        val callback = object : GnssMeasurementsEvent.Callback() {}
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return try {
                val registered = lm.registerGnssMeasurementsCallback(callback, mainHandler())
                if (registered) {
                    try {
                        lm.unregisterGnssMeasurementsCallback(callback)
                    } catch (t: Throwable) {
                        Logx.w(TAG, "unregister measurements probe failed", t)
                    }
                }
                registered
            } catch (t: Throwable) {
                Logx.w(TAG, "register measurements probe failed", t)
                false
            }
        }
        Logx.w(TAG, "probeMeasurements skipped: ACCESS_FINE_LOCATION 未授予")
        return false
    }

    /**
     * 真实注册一次导航电文回调来证明设备是否开放 GnssNavigationMessage。
     * 需要 ACCESS_FINE_LOCATION：权限检查写在调用处 if 条件内（lint 可见）+ try/catch。
     */
    fun probeNavigationMessages(context: Context, lm: LocationManager): Boolean {
        val callback = object : GnssNavigationMessage.Callback() {}
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return try {
                val registered = lm.registerGnssNavigationMessageCallback(callback, mainHandler())
                if (registered) {
                    try {
                        lm.unregisterGnssNavigationMessageCallback(callback)
                    } catch (t: Throwable) {
                        Logx.w(TAG, "unregister nav message probe failed", t)
                    }
                }
                registered
            } catch (t: Throwable) {
                Logx.w(TAG, "register nav message probe failed", t)
                false
            }
        }
        Logx.w(TAG, "probeNavigationMessages skipped: ACCESS_FINE_LOCATION 未授予")
        return false
    }

    /**
     * 真实注册一次 NMEA 监听来证明厂商是否开放 NMEA 语句。
     * 需要 ACCESS_FINE_LOCATION：权限检查写在调用处 if 条件内（lint 可见）+ try/catch。
     */
    fun probeNmea(context: Context, lm: LocationManager): Boolean {
        val listener = OnNmeaMessageListener { _, _ -> }
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return try {
                val registered = lm.addNmeaListener(listener, mainHandler())
                if (registered) {
                    try {
                        lm.removeNmeaListener(listener)
                    } catch (t: Throwable) {
                        Logx.w(TAG, "remove nmea probe failed", t)
                    }
                }
                registered
            } catch (t: Throwable) {
                Logx.w(TAG, "addNmeaListener probe failed", t)
                false
            }
        }
        Logx.w(TAG, "probeNmea skipped: ACCESS_FINE_LOCATION 未授予")
        return false
    }
}
