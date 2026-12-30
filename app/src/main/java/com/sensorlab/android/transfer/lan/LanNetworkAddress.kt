package com.sensorlab.android.transfer.lan

/**
 * 一个网络接口上的 IPv4 地址候选（纯数据，便于 JVM 单测）。
 * Android 侧由 LanTransferService 通过 NetworkInterface 采集后交给 [LanAddressPicker]。
 */
data class LanAddressCandidate(
    val interfaceName: String,
    val address: String,
    val up: Boolean,
    val loopback: Boolean,
    val ipv4: Boolean,
)

/**
 * 选择给 PC 显示的局域网 IPv4 地址（纯 Kotlin，可单测）。
 *
 * 优先 Wi-Fi / 热点接口（wlan、ap、swlan 前缀），其次其它非回环、非链路本地地址；
 * 找不到时返回 null（UI 如实显示“未获取到 Wi-Fi IP”，不伪造地址）。
 */
object LanAddressPicker {

    fun choose(candidates: List<LanAddressCandidate>): String? = candidates
        .asSequence()
        .filter { it.up && it.ipv4 && !it.loopback }
        .filter { !it.address.startsWith("169.254.") && !it.address.startsWith("0.") }
        .sortedWith(
            compareByDescending<LanAddressCandidate> {
                it.interfaceName.startsWith("wlan") || it.interfaceName.startsWith("ap") ||
                    it.interfaceName.startsWith("swlan")
            }.thenBy { it.interfaceName }.thenBy { it.address }
        )
        .firstOrNull()
        ?.address
}
