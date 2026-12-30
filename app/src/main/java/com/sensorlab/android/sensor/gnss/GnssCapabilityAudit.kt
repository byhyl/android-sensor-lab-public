package com.sensorlab.android.sensor.gnss

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Criteria
import android.location.GnssCapabilities
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationProvider
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.GnssAuditReport
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.Logx

/**
 * GNSS 能力 / provider / 天线审计（owner: GNSS 模块）。绝不抛出异常。
 *
 * 约定的能力位图（[GnssCapabilityBits]）是 App 自定义布局：Android 没有公开 HAL 的原始能力位掩码，
 * 因此这里把每个公开的 has*() 查询映射成固定的一位，位布局写在报告的 notes 里，
 * 下游可以按位比较不同设备。API 34 以下查询不到的细分能力保持为 0（不支持/未知），不猜。
 */
object GnssCapabilityAudit {

    private const val TAG = "GnssCapabilityAudit"

    /** App 自定义能力位图布局（每一位对应一个公开的 GnssCapabilities.has*() 查询）。 */
    object GnssCapabilityBits {
        /** GnssMeasurement 原始观测。 */
        const val MEASUREMENTS = 0x1L
        /** 导航电文（GnssNavigationMessage）。 */
        const val NAVIGATION_MESSAGES = 0x2L
        /** 天线信息（GnssAntennaInfo）。 */
        const val ANTENNA_INFO = 0x4L
        const val SINGLE_SHOT_FIX = 0x8L
        const val MSB = 0x10L
        const val MSA = 0x20L
        const val SCHEDULING = 0x40L
        const val ON_DEMAND_TIME = 0x80L
        const val GEOFENCING = 0x100L
        const val LOW_POWER_MODE = 0x200L
        const val SATELLITE_BLOCKLIST = 0x400L
        const val SATELLITE_PVT = 0x800L
        const val MEASUREMENT_CORRECTIONS = 0x1000L
        const val MEASUREMENT_CORRELATION_VECTORS = 0x2000L
        const val MEASUREMENT_CORRECTIONS_FOR_DRIVING = 0x4000L
        const val MEASUREMENT_CORRECTIONS_LOS_SATS = 0x8000L
        const val MEASUREMENT_CORRECTIONS_EXCESS_PATH_LENGTH = 0x10000L
        const val MEASUREMENT_CORRECTIONS_REFLECTING_PLANE = 0x20000L
        const val ACCUMULATED_DELTA_RANGE = 0x40000L
        const val POWER_TOTAL = 0x80000L
        const val POWER_SINGLEBAND_TRACKING = 0x100000L
        const val POWER_MULTIBAND_TRACKING = 0x200000L
        const val POWER_SINGLEBAND_ACQUISITION = 0x400000L
        const val POWER_MULTIBAND_ACQUISITION = 0x800000L
        const val POWER_OTHER_MODES = 0x1000000L
    }

    /** 能力字符串 + 位图累加器，避免重复样板代码。 */
    private class CapabilityAccumulator {
        val strings = ArrayList<String>()
        var bits = 0L

        fun add(name: String, supported: Boolean, bit: Long) {
            strings += "$name=" + if (supported) "支持" else "不支持"
            if (supported) bits = bits or bit
        }

        /** 三态能力：GnssCapabilities.CAPABILITY_{UNKNOWN,SUPPORTED,UNSUPPORTED}。 */
        fun addTriState(name: String, value: Int, bit: Long) {
            val text = when (value) {
                GnssCapabilities.CAPABILITY_SUPPORTED -> "支持"
                GnssCapabilities.CAPABILITY_UNSUPPORTED -> "不支持"
                else -> "未知"
            }
            strings += "$name=$text"
            if (value == GnssCapabilities.CAPABILITY_SUPPORTED) bits = bits or bit
        }
    }

    fun audit(context: Context): GnssAuditReport {
        val notes = ArrayList<String>()
        var errorMessage: String? = null
        var locationManagerPresent = false
        var gpsProviderEnabled = false
        var gpsProviderPresent = false
        var networkProviderPresent = false
        var passiveProviderPresent = false
        val capabilityStrings = ArrayList<String>()
        var capabilityBits = 0L
        var supportsMeasurements = false
        var supportsNavigationMessages = false
        var supportsAntennaInfo = false
        var antennaInfoCount = 0
        var yearOfHardware: String? = null
        var nmeaSupported = false
        var minDistanceSupported: Boolean? = null
        var accuracySupported: Boolean? = null

        val permissionGranted = Permissions.hasFineLocation(context)
        if (!permissionGranted) {
            notes += "缺少 ACCESS_FINE_LOCATION：provider/能力注册类探测可能被系统拒绝，结果按证据如实标记。"
        }

        val lm: LocationManager? = try {
            context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        } catch (t: Throwable) {
            Logx.w(TAG, "getSystemService(LOCATION_SERVICE) failed", t)
            null
        }
        if (lm == null) {
            errorMessage = "本机没有 LocationManager 服务：GNSS 完全不可用。"
            notes += errorMessage
        } else {
            locationManagerPresent = true

            // ---------- providers ----------
            val providers: List<String> = try {
                lm.allProviders ?: emptyList()
            } catch (t: Throwable) {
                Logx.w(TAG, "getAllProviders failed", t)
                notes += "LocationManager.getAllProviders() 异常：${t.javaClass.simpleName}: ${t.message}"
                emptyList()
            }
            gpsProviderPresent = providers.contains(LocationManager.GPS_PROVIDER)
            networkProviderPresent = providers.contains(LocationManager.NETWORK_PROVIDER)
            passiveProviderPresent = providers.contains(LocationManager.PASSIVE_PROVIDER)
            gpsProviderEnabled = try {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
            } catch (t: Throwable) {
                Logx.w(TAG, "isProviderEnabled(GPS) failed", t)
                false
            }
            notes += "Provider: GPS present=$gpsProviderPresent enabled=$gpsProviderEnabled, " +
                "network present=$networkProviderPresent, passive present=$passiveProviderPresent"
            if (!gpsProviderPresent) {
                notes += "未发现 GPS Provider：本机不具备卫星定位能力（不伪造任何定位数据）。"
            } else if (!gpsProviderEnabled) {
                notes += "GPS Provider 存在但当前被系统关闭：需要用户在系统设置中开启位置信息。"
            }

            // ---------- LocationProvider 能力（deprecated 但仍是唯一公开的属性查询） ----------
            try {
                @Suppress("DEPRECATION")
                val provider: LocationProvider? = lm.getProvider(LocationManager.GPS_PROVIDER)
                if (provider == null) {
                    notes += "LocationManager.getProvider(GPS) 返回 null（该 API 自 API 31 起 deprecated）：provider 属性未能查询。"
                } else {
                    // ACCURACY_FINE / ACCURACY_COARSE 定义在 Criteria 上（LocationProvider.getAccuracy() 返回这些值）。
                    @Suppress("DEPRECATION")
                    val fine = provider.accuracy == Criteria.ACCURACY_FINE
                    accuracySupported = fine
                    @Suppress("DEPRECATION")
                    val text = "GPS Provider 属性: accuracy=" + (if (fine) "FINE" else "COARSE") +
                        ", supportsAltitude=${provider.supportsAltitude()}" +
                        ", supportsBearing=${provider.supportsBearing()}" +
                        ", supportsSpeed=${provider.supportsSpeed()}" +
                        ", hasMonetaryCost=${provider.hasMonetaryCost()}" +
                        ", powerRequirement=${provider.powerRequirement}" +
                        ", requiresSatellite=${provider.requiresSatellite()}" +
                        ", requiresNetwork=${provider.requiresNetwork()}" +
                        ", requiresCell=${provider.requiresCell()}"
                    notes += text
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "getProvider failed", t)
                notes += "provider 属性查询异常：${t.javaClass.simpleName}: ${t.message}"
            }

            // ---------- minDistance 是否被系统接受（Android 没有查询接口，用一次注册探测证明） ----------
            if (gpsProviderPresent) {
                minDistanceSupported = probeMinDistanceRegistration(context, lm, notes)
            }

            // ---------- GnssCapabilities（API 30+） ----------
            // 注意：GnssCapabilities 类本身自 API 30 起才存在，因此该分支之外不出现它的任何方法调用。
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                notes += "API ${Build.VERSION.SDK_INT} < 30：系统不提供 GnssCapabilities，原始观测/导航电文/天线能力改用运行时注册探测。"
            } else {
                val caps: GnssCapabilities? = GnssProbes.capabilities(lm)
                if (caps == null) {
                    notes += "API ${Build.VERSION.SDK_INT}：getGnssCapabilities() 返回 null，能力改用运行时注册探测。"
                } else {
                val acc = CapabilityAccumulator()
                val declaredMeasurements = GnssProbes.declaredMeasurements(lm)
                if (declaredMeasurements != null) {
                    acc.add("measurements", declaredMeasurements, GnssCapabilityBits.MEASUREMENTS)
                } else {
                    acc.strings += "measurements=无法查询(API < 31)"
                }
                val declaredNav = GnssProbes.declaredNavigationMessages(lm)
                if (declaredNav != null) {
                    acc.add("navigationMessages", declaredNav, GnssCapabilityBits.NAVIGATION_MESSAGES)
                } else {
                    acc.strings += "navigationMessages=无法查询(API < 31)"
                }
                val declaredAntenna = GnssProbes.declaredAntennaInfo(lm)
                if (declaredAntenna != null) {
                    acc.add("antennaInfo", declaredAntenna, GnssCapabilityBits.ANTENNA_INFO)
                } else {
                    acc.strings += "antennaInfo=无法查询(API < 30)"
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    try {
                        acc.add("singleShotFix", caps.hasSingleShotFix(), GnssCapabilityBits.SINGLE_SHOT_FIX)
                        acc.add("msb", caps.hasMsb(), GnssCapabilityBits.MSB)
                        acc.add("msa", caps.hasMsa(), GnssCapabilityBits.MSA)
                        acc.add("scheduling", caps.hasScheduling(), GnssCapabilityBits.SCHEDULING)
                        acc.add("onDemandTime", caps.hasOnDemandTime(), GnssCapabilityBits.ON_DEMAND_TIME)
                        acc.add("geofencing", caps.hasGeofencing(), GnssCapabilityBits.GEOFENCING)
                        acc.add("lowPowerMode", caps.hasLowPowerMode(), GnssCapabilityBits.LOW_POWER_MODE)
                        acc.add("satelliteBlocklist", caps.hasSatelliteBlocklist(), GnssCapabilityBits.SATELLITE_BLOCKLIST)
                        acc.add("satellitePvt", caps.hasSatellitePvt(), GnssCapabilityBits.SATELLITE_PVT)
                        acc.add("measurementCorrections", caps.hasMeasurementCorrections(), GnssCapabilityBits.MEASUREMENT_CORRECTIONS)
                        acc.add("measurementCorrelationVectors", caps.hasMeasurementCorrelationVectors(), GnssCapabilityBits.MEASUREMENT_CORRELATION_VECTORS)
                        acc.add("measurementCorrectionsForDriving", caps.hasMeasurementCorrectionsForDriving(), GnssCapabilityBits.MEASUREMENT_CORRECTIONS_FOR_DRIVING)
                        acc.add("measurementCorrectionsLosSats", caps.hasMeasurementCorrectionsLosSats(), GnssCapabilityBits.MEASUREMENT_CORRECTIONS_LOS_SATS)
                        acc.add("measurementCorrectionsExcessPathLength", caps.hasMeasurementCorrectionsExcessPathLength(), GnssCapabilityBits.MEASUREMENT_CORRECTIONS_EXCESS_PATH_LENGTH)
                        acc.add("measurementCorrectionsReflectingPlane", caps.hasMeasurementCorrectionsReflectingPlane(), GnssCapabilityBits.MEASUREMENT_CORRECTIONS_REFLECTING_PLANE)
                        acc.add("powerTotal", caps.hasPowerTotal(), GnssCapabilityBits.POWER_TOTAL)
                        acc.add("powerSinglebandTracking", caps.hasPowerSinglebandTracking(), GnssCapabilityBits.POWER_SINGLEBAND_TRACKING)
                        acc.add("powerMultibandTracking", caps.hasPowerMultibandTracking(), GnssCapabilityBits.POWER_MULTIBAND_TRACKING)
                        acc.add("powerSinglebandAcquisition", caps.hasPowerSinglebandAcquisition(), GnssCapabilityBits.POWER_SINGLEBAND_ACQUISITION)
                        acc.add("powerMultibandAcquisition", caps.hasPowerMultibandAcquisition(), GnssCapabilityBits.POWER_MULTIBAND_ACQUISITION)
                        acc.add("powerOtherModes", caps.hasPowerOtherModes(), GnssCapabilityBits.POWER_OTHER_MODES)
                        acc.addTriState("accumulatedDeltaRange", caps.hasAccumulatedDeltaRange(), GnssCapabilityBits.ACCUMULATED_DELTA_RANGE)
                        val signalTypes = caps.gnssSignalTypes
                        if (signalTypes.isNullOrEmpty()) {
                            acc.strings += "gnssSignalTypes=空（厂商未上报信号类型）"
                        } else {
                            acc.strings += "gnssSignalTypes=${signalTypes.size} 个"
                            for (signal in signalTypes.take(24)) {
                                val name = GnssMeasurementParser.constellationName(signal.constellationType)
                                val mhz = Fmt.number(signal.carrierFrequencyHz / 1_000_000.0, 3)
                                acc.strings += "  signal: $name ${mhz} MHz ${signal.codeType ?: ""}"
                            }
                            if (signalTypes.size > 24) acc.strings += "  … 其余 ${signalTypes.size - 24} 个信号类型略"
                        }
                    } catch (t: Throwable) {
                        Logx.w(TAG, "API 34 capabilities failed", t)
                        notes += "API 34 细分能力查询异常：${t.javaClass.simpleName}: ${t.message}"
                    }
                } else {
                    notes += "API ${Build.VERSION.SDK_INT} < 34：单次定位/电源模式/测距改正等细分能力位不可查询。"
                }
                capabilityStrings += acc.strings
                capabilityBits = capabilityBits or acc.bits
                }
            }

            // ---------- 注册探测：原始观测 / 导航电文（比能力声明更强的证据） ----------
            val declaredMeasurements = GnssProbes.declaredMeasurements(lm)
            var measurements = declaredMeasurements == true
            if (!measurements && permissionGranted) {
                if (GnssProbes.probeMeasurements(context, lm)) {
                    measurements = true
                    if (declaredMeasurements == false) {
                        notes += "系统能力声明不支持 measurements，但 GnssMeasurementsEvent 回调注册成功：以实际注册结果为准。"
                    }
                }
            }
            supportsMeasurements = measurements
            if (supportsMeasurements) {
                capabilityBits = capabilityBits or GnssCapabilityBits.MEASUREMENTS
            } else {
                notes += if (permissionGranted) {
                    "GnssMeasurement 原始观测不可用：本机不会产生 gnss/measurements.csv 观测行（不伪造观测）。"
                } else {
                    "缺少精确定位权限，无法注册探测 GnssMeasurement：原始观测支持状态未验证。"
                }
            }

            val declaredNavMessages = GnssProbes.declaredNavigationMessages(lm)
            var navMessages = declaredNavMessages == true
            if (!navMessages && permissionGranted) {
                if (GnssProbes.probeNavigationMessages(context, lm)) {
                    navMessages = true
                    if (declaredNavMessages == false) {
                        notes += "系统能力声明不支持导航电文，但 GnssNavigationMessage 回调注册成功：以实际注册结果为准。"
                    }
                }
            }
            supportsNavigationMessages = navMessages
            if (supportsNavigationMessages) {
                capabilityBits = capabilityBits or GnssCapabilityBits.NAVIGATION_MESSAGES
            }

            // ---------- 天线信息（getGnssAntennaInfos 自 API 31 起） ----------
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val antennaInfos = lm.gnssAntennaInfos
                    antennaInfoCount = antennaInfos?.size ?: 0
                    supportsAntennaInfo = supportsAntennaInfo || antennaInfoCount > 0
                    if (antennaInfoCount == 0) {
                        notes += "GnssAntennaInfo: 空列表（厂商未提供天线相位中心信息，属常见情况）。"
                    } else {
                        notes += "GnssAntennaInfo: $antennaInfoCount 条。"
                        val first = antennaInfos?.firstOrNull()
                        if (first != null) {
                            val pco = first.phaseCenterOffset
                            notes += "天线[0]: carrier=${Fmt.number(first.carrierFrequencyMHz, 3)} MHz, " +
                                "PCO=(${Fmt.number(pco.xOffsetMm, 2)}, ${Fmt.number(pco.yOffsetMm, 2)}, ${Fmt.number(pco.zOffsetMm, 2)}) mm"
                        }
                    }
                    if (supportsAntennaInfo) capabilityBits = capabilityBits or GnssCapabilityBits.ANTENNA_INFO
                } catch (t: Throwable) {
                    Logx.w(TAG, "getGnssAntennaInfos failed", t)
                    notes += "getGnssAntennaInfos() 异常：${t.javaClass.simpleName}: ${t.message}"
                }
            } else {
                notes += "API ${Build.VERSION.SDK_INT} < 31：getGnssAntennaInfos() 自 API 31 起提供，无法查询天线信息。"
            }

            // ---------- 硬件年份（API 28+） ----------
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val year = lm.gnssYearOfHardware
                    yearOfHardware = if (year > 0) year.toString() else null
                    val model = try {
                        lm.gnssHardwareModelName
                    } catch (t: Throwable) {
                        null
                    }
                    notes += "GNSS 硬件年份=${yearOfHardware ?: "未报告(0)"}, 硬件型号=${model ?: "未报告"}"
                } catch (t: Throwable) {
                    Logx.w(TAG, "getGnssYearOfHardware failed", t)
                    notes += "GNSS 硬件年份查询异常：${t.javaClass.simpleName}: ${t.message}"
                }
            } else {
                notes += "API ${Build.VERSION.SDK_INT} < 28：GNSS 硬件年份不可查询。"
            }

            // ---------- NMEA ----------
            nmeaSupported = GnssProbes.probeNmea(context, lm)
            notes += when {
                nmeaSupported -> "addNmeaListener 注册成功：可记录原始 NMEA 语句。"
                !permissionGranted -> "addNmeaListener 注册失败（可能缺少 ACCESS_FINE_LOCATION，或厂商未开放 NMEA）。"
                else -> "addNmeaListener 注册失败：系统/厂商未开放 NMEA 语句。"
            }

            notes += "能力位图布局（App 自定义，Android 未公开 HAL 原始位掩码）: " +
                "measurements=0x1, navMessages=0x2, antennaInfo=0x4, singleShotFix=0x8, msb=0x10, msa=0x20, " +
                "scheduling=0x40, onDemandTime=0x80, geofencing=0x100, lowPowerMode=0x200, satelliteBlocklist=0x400, " +
                "satellitePvt=0x800, measurementCorrections=0x1000, correlationVectors=0x2000, correctionsForDriving=0x4000, " +
                "correctionsLosSats=0x8000, correctionsExcessPathLength=0x10000, correctionsReflectingPlane=0x20000, " +
                "accumulatedDeltaRange=0x40000, powerTotal=0x80000, powerSinglebandTracking=0x100000, " +
                "powerMultibandTracking=0x200000, powerSinglebandAcquisition=0x400000, powerMultibandAcquisition=0x800000, " +
                "powerOtherModes=0x1000000"
        }

        return GnssAuditReport(
            locationManagerPresent = locationManagerPresent,
            gpsProviderEnabled = gpsProviderEnabled,
            gpsProviderPresent = gpsProviderPresent,
            networkProviderPresent = networkProviderPresent,
            passiveProviderPresent = passiveProviderPresent,
            gnssCapabilities = capabilityStrings,
            gnssCapabilityBits = capabilityBits,
            supportsMeasurements = supportsMeasurements,
            supportsNavigationMessages = supportsNavigationMessages,
            supportsAntennaInfo = supportsAntennaInfo,
            antennaInfoCount = antennaInfoCount,
            yearOfHardware = yearOfHardware,
            nmeaSupported = nmeaSupported,
            minDistanceSupported = minDistanceSupported,
            accuracySupported = accuracySupported,
            notes = notes,
            errorMessage = errorMessage,
        )
    }

    /**
     * 用一次"注册 + 立刻注销"的探测证明系统接受 requestLocationUpdates 的 minDistance 参数。
     * 只证明系统接受该参数，不保证厂商严格按距离过滤（Android 没有对应查询接口）。
     */
    private fun probeMinDistanceRegistration(
        context: Context,
        lm: LocationManager,
        notes: MutableList<String>,
    ): Boolean? {
        val listener = object : LocationListener {
            override fun onLocationChanged(location: android.location.Location) = Unit
            override fun onProviderDisabled(provider: String) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        // 权限检查写在调用处的 if 条件里（lint MissingPermission 可见），并整体 try/catch（含 SecurityException）。
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return try {
                val handler = Handler(Looper.getMainLooper())
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 1.0f, listener, handler.looper)
                try {
                    lm.removeUpdates(listener)
                } catch (t: Throwable) {
                    Logx.w(TAG, "removeUpdates for minDistance probe failed", t)
                }
                notes += "带 minDistance=1 m 的 requestLocationUpdates 注册探测成功（仅证明系统接受该参数，不保证厂商严格按距离过滤）。"
                true
            } catch (t: Throwable) {
                Logx.w(TAG, "minDistance probe failed", t)
                notes += "带 minDistance 的注册探测失败：${t.javaClass.simpleName}: ${t.message}"
                null
            }
        }
        notes += "缺少精确定位权限：跳过 minDistance 注册探测（未验证，不假设支持）。"
        return null
    }
}
