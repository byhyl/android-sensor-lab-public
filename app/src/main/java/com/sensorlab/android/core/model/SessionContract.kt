package com.sensorlab.android.core.model

/**
 * App 侧会话数据契约（docs/FRAMEWORK_REFERENCE.md §2.6）的唯一定义处。
 *
 * 目标：会话目录里的文件名、manifest schema 字符串与版本号不得再散落在 recorder / quality /
 * storage / tests 各处，需要变更时只改这一个文件。
 *
 * 版本策略（与 PC 导入器共享）：
 *  - schema 字符串统一为 `sensorlab.<kind>/vN`，major 版本表达不兼容变更；
 *  - 新字段只增不删；读取方按 major 版本判断能否处理；
 *  - 旧会话（v1 时代）没有 schema 字段，读取方必须按 v1 兼容处理。
 */
object SessionContract {

    // ------------------------------------------------------------------------------------------
    // session_manifest.json
    // ------------------------------------------------------------------------------------------

    /** 会话结束时的 manifest 文件名（相对会话根目录）。 */
    const val MANIFEST_FILE = "session_manifest.json"

    /** 当前 App 写出的 manifest schema 标识。 */
    const val MANIFEST_SCHEMA = "sensorlab.session/v2"

    /** 与 [MANIFEST_SCHEMA] 对应的整数版本，写入 manifest 的 schema_version 字段。 */
    const val MANIFEST_SCHEMA_VERSION = 2

    /** App 仍能读取的最老 manifest major 版本（v1 会话没有 schema 字段，同样按 v1 兼容）。 */
    const val MIN_SUPPORTED_MANIFEST_SCHEMA_VERSION = 1

    /**
     * 采集方案（RecordingProfile）的 schema 标识。
     *
     * 同时用于 assets/profiles 的解析（[com.sensorlab.android.core.recording.RecordingProfile.SCHEMA]）
     * 与 manifest 的 profile_schema 字段，保证“方案定义”和“会话引用”不会各写一份版本号。
     */
    const val PROFILE_SCHEMA = "sensorlab.profile/v1"

    // ------------------------------------------------------------------------------------------
    // 会话内其它 JSON（sidecar）；这些文件沿用 v1 schema，manifest 单独演进到 v2。
    // ------------------------------------------------------------------------------------------

    const val METADATA_FILE = "metadata.json"
    const val TIMEBASE_FILE = "timebase.json"
    const val DEVICE_CAPABILITIES_FILE = "device_capabilities.json"

    /** 采集开始时写入的传感器通道元数据快照。 */
    const val SENSOR_CATALOGUE_FILE = "quality/sensor_catalogue.json"

    /** 会话结束后写入的“实际 CSV 表头 + CSV 约定”说明。 */
    const val QUALITY_SCHEMA_FILE = "quality/schema.json"

    /** metadata / timebase / sensor catalogue / quality schema 共用的 sidecar schema 版本。 */
    const val SIDECAR_SCHEMA_VERSION = 1

    private val MANIFEST_SCHEMA_PATTERN = Regex("^sensorlab\\.session/v(\\d+)$")

    /** 从 schema 字符串解析 major 版本；格式非法时返回 null。 */
    fun schemaMajorVersion(schema: String?): Int? {
        if (schema == null) return null
        val match = MANIFEST_SCHEMA_PATTERN.matchEntire(schema.trim()) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()
    }

    /**
     * 当前 App 能否读取某个 manifest schema。
     *
     * - null：v1 时代的会话没有 schema 字段，视为兼容；
     * - `sensorlab.session/v1` / `v2`：兼容；
     * - 更高 major 或其它字符串：拒绝（字段语义可能已变化）。
     */
    fun isSupportedManifestSchema(schema: String?): Boolean {
        if (schema == null) return true
        val major = schemaMajorVersion(schema) ?: return false
        return major in MIN_SUPPORTED_MANIFEST_SCHEMA_VERSION..MANIFEST_SCHEMA_VERSION
    }

    /** 由版本号生成 schema 字符串（如 2 -> "sensorlab.session/v2"）。 */
    fun manifestSchemaRef(version: Int): String = "sensorlab.session/v" + version
}
