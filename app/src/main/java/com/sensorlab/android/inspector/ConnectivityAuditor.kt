package com.sensorlab.android.inspector

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.nfc.NfcManager
import android.os.Build
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.ConnectivityAudit
import com.sensorlab.android.core.util.Logx

/**
 * USB / Bluetooth / BLE / Wi-Fi / NFC interface audit for the Hardware Inspector.
 *
 * Every access is wrapped: a missing service, a missing permission or a vendor restricted API can
 * only ever downgrade one line of the report, never abort the audit and never fake a value.
 *
 * The audit is intentionally **read only**:
 *  - USB: only [UsbManager.getDeviceList] (no device open, no permission request).
 *  - Bluetooth: adapter existence / enabled flag only (no scan, no bond, no MAC address).
 *  - Wi-Fi: manager existence / enabled flag only (no scan, no SSID/BSSID/MAC).
 *  - NFC: adapter existence / enabled flag only.
 */
internal object ConnectivityAuditor {

    private const val TAG = "ConnectivityAuditor"

    /**
     * High sampling rate sensor feature. The framework constant is not available in this compileSdk,
     * so the documented feature string is used and gated to the API level that defines it.
     */
    private const val FEATURE_SENSOR_HIGH_SAMPLING_RATE = "android.hardware.sensor.high_sampling_rate"

    /** Notes written when a switch state exists but cannot be read; the UI keys off these prefixes. */
    const val NOTE_BLUETOOTH_UNREADABLE = "蓝牙开关状态不可读"
    const val NOTE_BLE_SCANNER_UNREADABLE = "BLE 扫描器状态不可读"
    const val NOTE_WIFI_UNREADABLE = "Wi-Fi 开关状态不可读"
    const val NOTE_NFC_UNREADABLE = "NFC 开关状态不可读"

    fun audit(context: Context): ConnectivityAudit {
        val app = context.applicationContext ?: context
        val packageManager = app.packageManager
        val notes = ArrayList<String>()

        fun hasFeature(feature: String): Boolean =
            runCatching { packageManager.hasSystemFeature(feature) }.getOrDefault(false)

        val usbHostSupported = hasFeature(PackageManager.FEATURE_USB_HOST)
        val usbDeviceCount = if (usbHostSupported) readUsbDeviceCount(app, notes) else 0
        if (usbHostSupported) {
            notes.add("USB Host 可用，当前连接 $usbDeviceCount 个 USB 设备；审计只读取设备数量，不打开设备、不申请 USB 访问权限。")
        } else {
            notes.add("系统未声明 android.hardware.usb.host：本机不能作为 USB Host 读取外设。")
        }

        val bluetoothSupported = hasFeature(PackageManager.FEATURE_BLUETOOTH)
        val bleSupported = hasFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        val bluetooth = readBluetoothState(app, bluetoothSupported, notes)
        if (!bluetoothSupported) {
            notes.add("系统未声明蓝牙特性：BT/BLE 不可用。")
        } else if (!bleSupported) {
            notes.add("系统声明蓝牙但未声明 BLE：只能审计经典蓝牙。")
        }
        if (bluetoothSupported) {
            notes.add("蓝牙审计只读取适配器可用性/开关状态，不扫描、不配对、不读取 MAC 地址；本应用未声明蓝牙运行权限。")
        }

        val wifiFeature = hasFeature(PackageManager.FEATURE_WIFI)
        val wifi = readWifiState(app, wifiFeature, notes)
        notes.add("Wi-Fi 审计只读取管理器与开关状态，不扫描、不读取 SSID/BSSID/MAC。")

        val nfcSupported = hasFeature(PackageManager.FEATURE_NFC)
        val nfc = readNfcState(app, nfcSupported, notes)
        if (!nfcSupported) {
            notes.add("系统未声明 NFC 特性：NFC 不可用。")
        }

        val highRateFeature = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            hasFeature(FEATURE_SENSOR_HIGH_SAMPLING_RATE)
        val highRatePermission = runCatching { Permissions.hasHighSamplingRate(app) }.getOrDefault(false)
        if (highRateFeature && !highRatePermission) {
            notes.add("系统声明支持高频传感器，但 App 缺少 HIGH_SAMPLING_RATE_SENSORS，>200 Hz 请求会被限幅。")
        }

        notes.add("连接性审计不读取任何硬件标识（MAC/SSID/IMEI/序列号）。")

        return ConnectivityAudit(
            usbHostSupported = usbHostSupported,
            usbDeviceCount = usbDeviceCount,
            bluetoothSupported = bluetoothSupported,
            bluetoothEnabled = bluetooth.enabled,
            bleSupported = bleSupported,
            bleScannerAvailable = bluetooth.scannerAvailable,
            wifiSupported = wifi.supported,
            wifiEnabled = wifi.enabled,
            nfcSupported = nfcSupported,
            nfcEnabled = nfc.enabled,
            gpsFeature = hasFeature(PackageManager.FEATURE_LOCATION_GPS),
            accelerometerFeature = hasFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER),
            gyroscopeFeature = hasFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE),
            compassFeature = hasFeature(PackageManager.FEATURE_SENSOR_COMPASS),
            barometerFeature = hasFeature(PackageManager.FEATURE_SENSOR_BAROMETER),
            lightSensorFeature = hasFeature(PackageManager.FEATURE_SENSOR_LIGHT),
            proximitySensorFeature = hasFeature(PackageManager.FEATURE_SENSOR_PROXIMITY),
            cameraFeature = hasFeature(PackageManager.FEATURE_CAMERA),
            cameraAnyFeature = hasFeature(PackageManager.FEATURE_CAMERA_ANY),
            telephonyFeature = hasFeature(PackageManager.FEATURE_TELEPHONY),
            sensorHighRateFeature = highRateFeature,
            notes = notes,
        )
    }

    // ------------------------------------------------------------------ subsystems

    private fun readUsbDeviceCount(context: Context, notes: MutableList<String>): Int = try {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (usbManager == null) {
            notes.add("UsbManager 服务不可用：无法读取 USB 设备列表。")
            0
        } else {
            usbManager.deviceList?.size ?: 0
        }
    } catch (t: Throwable) {
        Logx.w(TAG, "USB device list read failed", t)
        notes.add("USB 设备列表读取失败：${describeError(t)}")
        0
    }

    private data class BluetoothState(val enabled: Boolean, val scannerAvailable: Boolean)

    private fun readBluetoothState(
        context: Context,
        supported: Boolean,
        notes: MutableList<String>,
    ): BluetoothState {
        if (!supported) return BluetoothState(enabled = false, scannerAvailable = false)
        val adapter = try {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            manager?.adapter
        } catch (t: Throwable) {
            Logx.w(TAG, "BluetoothAdapter unavailable", t)
            notes.add("$NOTE_BLUETOOTH_UNREADABLE：${describeError(t)}（可能缺少 BLUETOOTH/BLUETOOTH_CONNECT 权限）")
            null
        }
        if (adapter == null) {
            if (notes.none { it.startsWith(NOTE_BLUETOOTH_UNREADABLE) }) {
                notes.add("$NOTE_BLUETOOTH_UNREADABLE：BluetoothAdapter 不可用（服务缺失或受权限限制）")
            }
            return BluetoothState(enabled = false, scannerAvailable = false)
        }
        var enabled = false
        try {
            enabled = adapter.isEnabled
        } catch (t: Throwable) {
            notes.add("$NOTE_BLUETOOTH_UNREADABLE：${describeError(t)}（Android 12+ 读取开关需要 BLUETOOTH_CONNECT）")
        }
        var scannerAvailable = false
        try {
            scannerAvailable = adapter.bluetoothLeScanner != null
        } catch (t: Throwable) {
            notes.add("$NOTE_BLE_SCANNER_UNREADABLE：${describeError(t)}（Android 12+ 需要 BLUETOOTH_SCAN/BLUETOOTH_CONNECT）")
        }
        return BluetoothState(enabled = enabled, scannerAvailable = scannerAvailable)
    }

    private data class WifiState(val supported: Boolean, val enabled: Boolean)

    @Suppress("DEPRECATION")
    private fun readWifiState(
        context: Context,
        wifiFeature: Boolean,
        notes: MutableList<String>,
    ): WifiState {
        val manager = try {
            context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (t: Throwable) {
            Logx.w(TAG, "WifiManager unavailable", t)
            notes.add("$NOTE_WIFI_UNREADABLE：WifiManager 不可用（${describeError(t)}）")
            null
        }
        val supported = wifiFeature || manager != null
        if (!supported) {
            notes.add("系统未声明 Wi-Fi 特性：Wi-Fi 不可用。")
            return WifiState(supported = false, enabled = false)
        }
        if (manager == null) {
            notes.add("$NOTE_WIFI_UNREADABLE：系统声明 Wi-Fi 但 WifiManager 服务不可用（可能被定制系统隐藏）")
            return WifiState(supported = true, enabled = false)
        }
        var enabled = false
        try {
            enabled = manager.isWifiEnabled
        } catch (t: Throwable) {
            notes.add("$NOTE_WIFI_UNREADABLE：${describeError(t)}")
        }
        return WifiState(supported = true, enabled = enabled)
    }

    private data class NfcState(val enabled: Boolean)

    private fun readNfcState(
        context: Context,
        supported: Boolean,
        notes: MutableList<String>,
    ): NfcState {
        if (!supported) return NfcState(enabled = false)
        val adapter = try {
            val manager = context.getSystemService(Context.NFC_SERVICE) as? NfcManager
            manager?.defaultAdapter
        } catch (t: Throwable) {
            Logx.w(TAG, "NfcAdapter unavailable", t)
            notes.add("$NOTE_NFC_UNREADABLE：${describeError(t)}")
            null
        }
        if (adapter == null) {
            notes.add("$NOTE_NFC_UNREADABLE：系统声明 NFC 但 NfcAdapter 不可用（服务被隐藏或权限受限）")
            return NfcState(enabled = false)
        }
        var enabled = false
        try {
            enabled = adapter.isEnabled
        } catch (t: Throwable) {
            notes.add("$NOTE_NFC_UNREADABLE：${describeError(t)}")
        }
        return NfcState(enabled = enabled)
    }

    private fun describeError(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message ?: "无详细信息"}"
}
