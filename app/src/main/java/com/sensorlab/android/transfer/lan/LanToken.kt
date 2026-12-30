package com.sensorlab.android.transfer.lan

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.Random

/**
 * 6 位一次性访问码（token）。
 *
 * - 服务启动时随机生成，停止/退出即失效（不会持久化到磁盘）；
 * - 比较使用常量时间比较，避免按字符提前返回造成可观测的时间差；
 * - 纯 Kotlin，可注入 [Random] 做确定性单测。
 */
object LanToken {

    private const val MODULUS = 1_000_000

    /** 生成 6 位十进制访问码（000000..999999，保留前导 0）。 */
    fun generate(random: Random = SecureRandom()): String {
        val value = random.nextInt(MODULUS)
        return String.format(Locale.ROOT, "%06d", value)
    }

    /** 常量时间比较；expected 为空或 provided 为 null 时直接返回 false。 */
    fun matches(expected: String?, provided: String?): Boolean {
        if (expected.isNullOrEmpty() || provided == null) return false
        val a = expected.toByteArray(Charsets.UTF_8)
        val b = provided.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    /** 仅为 6 位数字才是合法访问码格式（用于请求头初筛）。 */
    fun hasValidFormat(token: String?): Boolean =
        token != null && token.length == LanProtocol.TOKEN_DIGITS && token.all { it in '0'..'9' }
}
