package com.sensorlab.android.core.recording

import com.sensorlab.android.core.model.SessionContract
import com.sensorlab.android.core.util.JsonValue

/**
 * 内置“采集 Profile”：一次采集的数据源组合 / 采样率 / 时长 / 后处理声明。
 *
 * 设计借鉴 phyphox “实验定义”的配置驱动思路，但只保留采集配置这一层，不引入脚本或表达式引擎。
 * 契约：
 *  - schema 固定为 [SCHEMA]（sensorlab.profile/v1）；
 *  - 内置 profile 以 assets/profiles/ 目录下的 .json 文件随 APK 分发（见 [RecordingProfileAssets]）；
 *  - 本文件是纯 Kotlin（不依赖 android.*），因此可在 JVM 单测中完整覆盖正常 / 缺字段 / 未知 source /
 *    非法 JSON 等路径；
 *  - JSON 解析复用项目自带的零依赖 [JsonValue]，而不是 Android 的 org.json：local unit test 中
 *    android.jar 的 org.json 只是 stub（testOptions.unitTests.isReturnDefaultValues=true），无法真正
 *    解析，会迫使测试依赖新增第三方库，违反“不新增依赖”的硬约束。
 *
 * 兼容策略：
 *  - 未知顶层字段忽略（新字段只增不删）；
 *  - 未知 sources[].type 必须报错，绝不静默丢弃数据源；
 *  - schema 只接受 v1，其它版本明确报错；
 *  - post 是前向兼容扩展点，未知后处理类型原样保留（本阶段不执行后处理）。
 */
data class RecordingProfile(
    val id: String,
    val name: String,
    val description: String,
    val durationSeconds: Double?,
    val sources: List<ProfileSource>,
    val post: List<ProfilePostStep> = emptyList(),
    val schema: String = SCHEMA,
) {

    fun toJson(): JsonValue = JsonValue.obj(
        "schema" to JsonValue.of(schema),
        "id" to JsonValue.of(id),
        "name" to JsonValue.of(name),
        "description" to JsonValue.of(description),
        "duration_s" to (durationSeconds?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "sources" to JsonValue.arr(sources.map { it.toJson() }),
        "post" to JsonValue.arr(post.map { it.toJson() }),
    )

    companion object {

        /** profile 契约标识；major 版本变化时必须同步修改解析器。唯一来源见 [SessionContract.PROFILE_SCHEMA]。 */
        const val SCHEMA = SessionContract.PROFILE_SCHEMA

        /** profile id 用作文件名 / manifest 引用，限制为安全字符。 */
        private val ID_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,63}")

        private val SUPPORTED_SOURCE_TYPES = listOf(
            ProfileSource.Imu.TYPE,
            ProfileSource.Environment.TYPE,
            ProfileSource.Gnss.TYPE,
            ProfileSource.Camera.TYPE,
        )

        /**
         * 从 JSON 文本解析一个 profile。纯函数，不访问文件 / Android API。
         *
         * @return [ProfileParseResult.Success] 或带明确错误码的 [ProfileParseResult.Failure]；
         *         本方法不会抛异常。
         */
        fun parse(text: String?): ProfileParseResult = try {
            ProfileParseResult.Success(parseInternal(text))
        } catch (e: ProfileValidationException) {
            ProfileParseResult.Failure(e.error)
        } catch (t: Throwable) {
            // 兜底：任何未预期的异常都转成明确错误，绝不把半解析结果交给调用方。
            ProfileParseResult.Failure(
                ProfileError(
                    code = ProfileErrorCode.INVALID_JSON,
                    message = "profile JSON 解析失败：" + (t.message ?: t.javaClass.simpleName),
                )
            )
        }

        private fun parseInternal(text: String?): RecordingProfile {
            if (text.isNullOrBlank()) {
                throw fail(ProfileErrorCode.EMPTY_INPUT, "profile 内容为空")
            }
            val root = try {
                JsonValue.parse(text)
            } catch (t: Throwable) {
                throw fail(
                    ProfileErrorCode.INVALID_JSON,
                    "profile JSON 解析失败：" + (t.message ?: t.javaClass.simpleName),
                )
            }
            val obj = root.asObjectOrNull()
                ?: throw fail(ProfileErrorCode.ROOT_NOT_OBJECT, "profile 根节点必须是 JSON 对象")

            val schema = obj["schema"]?.asStringOrNull()?.trim()
            if (schema == null) {
                throw fail(ProfileErrorCode.SCHEMA_MISSING, "缺少 schema 字段：必须是 $SCHEMA", "schema")
            }
            if (schema != SCHEMA) {
                throw fail(
                    ProfileErrorCode.SCHEMA_UNSUPPORTED,
                    "不支持的 profile schema：\"$schema\"（仅支持 $SCHEMA）",
                    "schema",
                )
            }

            val id = obj["id"]?.asStringOrNull()?.trim()
            if (id.isNullOrEmpty()) {
                throw fail(ProfileErrorCode.ID_MISSING, "缺少 id 字段", "id")
            }
            if (!ID_PATTERN.matches(id)) {
                throw fail(
                    ProfileErrorCode.ID_INVALID,
                    "id \"$id\" 不合法：只能使用小写字母 / 数字 / 下划线 / 连字符，以字母或数字开头，最长 64 字符",
                    "id",
                )
            }

            val name = obj["name"]?.asStringOrNull()?.trim()
            if (name.isNullOrEmpty()) {
                throw fail(ProfileErrorCode.NAME_MISSING, "缺少 name 字段", "name")
            }

            val descriptionRaw = obj["description"]
            if (descriptionRaw != null && descriptionRaw !is JsonValue.Null && descriptionRaw.asStringOrNull() == null) {
                throw fail(ProfileErrorCode.DESCRIPTION_INVALID, "description 必须是字符串", "description")
            }
            val description = descriptionRaw?.asStringOrNull()?.trim().orEmpty()

            val durationSeconds = optionalPositiveNumber(
                raw = obj["duration_s"],
                field = "duration_s",
                code = ProfileErrorCode.DURATION_INVALID,
                unit = " s",
            )

            val sourceArray = obj["sources"]?.asArrayOrNull()
                ?: throw fail(ProfileErrorCode.SOURCES_MISSING, "缺少 sources 数组", "sources")
            if (sourceArray.isEmpty()) {
                throw fail(ProfileErrorCode.SOURCES_EMPTY, "sources 不能为空：profile 至少需要一个数据源", "sources")
            }
            val sources = sourceArray.mapIndexed { index, item -> parseSource(item, index) }

            val postRaw = obj["post"]
            val post = if (postRaw == null || postRaw is JsonValue.Null) {
                emptyList()
            } else {
                val postArray = postRaw.asArrayOrNull()
                    ?: throw fail(ProfileErrorCode.POST_INVALID, "post 必须是数组", "post")
                postArray.mapIndexed { index, item ->
                    val step = item.asObjectOrNull()
                        ?: throw fail(ProfileErrorCode.POST_INVALID, "post[$index] 必须是 JSON 对象", "post")
                    val type = step["type"]?.asStringOrNull()?.trim()
                    if (type.isNullOrEmpty()) {
                        throw fail(ProfileErrorCode.POST_INVALID, "post[$index] 缺少 type 字段", "post")
                    }
                    ProfilePostStep(
                        type = type,
                        report = optionalBoolean(
                            raw = step["report"],
                            field = "post[$index].report",
                            code = ProfileErrorCode.POST_INVALID,
                            default = false,
                        ),
                    )
                }
            }

            return RecordingProfile(
                id = id,
                name = name,
                description = description,
                durationSeconds = durationSeconds,
                sources = sources,
                post = post,
                schema = schema,
            )
        }

        private fun parseSource(item: JsonValue, index: Int): ProfileSource {
            val label = "sources[$index]"
            val source = item.asObjectOrNull()
                ?: throw fail(ProfileErrorCode.SOURCE_NOT_OBJECT, "$label 必须是 JSON 对象", label)
            val type = source["type"]?.asStringOrNull()?.trim()
            if (type.isNullOrEmpty()) {
                throw fail(ProfileErrorCode.SOURCE_TYPE_MISSING, "$label 缺少 type 字段", "$label.type")
            }
            return when (type) {
                ProfileSource.Imu.TYPE -> ProfileSource.Imu(
                    sensors = requiredStringList(
                        raw = source["sensors"],
                        field = "$label.sensors",
                        code = ProfileErrorCode.IMU_SENSORS_INVALID,
                    ),
                    rateHz = optionalPositiveNumber(
                        raw = source["rate_hz"],
                        field = "$label.rate_hz",
                        code = ProfileErrorCode.IMU_RATE_INVALID,
                        unit = " Hz",
                    ),
                )

                ProfileSource.Environment.TYPE -> ProfileSource.Environment(
                    channels = requiredStringList(
                        raw = source["channels"],
                        field = "$label.channels",
                        code = ProfileErrorCode.ENVIRONMENT_CHANNELS_INVALID,
                    ),
                    rateHz = optionalPositiveNumber(
                        raw = source["rate_hz"],
                        field = "$label.rate_hz",
                        code = ProfileErrorCode.ENVIRONMENT_RATE_INVALID,
                        unit = " Hz",
                    ),
                )

                ProfileSource.Gnss.TYPE -> ProfileSource.Gnss(
                    raw = optionalBoolean(
                        raw = source["raw"],
                        field = "$label.raw",
                        code = ProfileErrorCode.GNSS_OPTION_INVALID,
                        default = true,
                    ),
                    nmea = optionalBoolean(
                        raw = source["nmea"],
                        field = "$label.nmea",
                        code = ProfileErrorCode.GNSS_OPTION_INVALID,
                        default = false,
                    ),
                )

                ProfileSource.Camera.TYPE -> {
                    val roleRaw = source["role"]
                    val role = if (roleRaw == null || roleRaw is JsonValue.Null) {
                        ProfileSource.Camera.ROLE_BACK
                    } else {
                        val parsed = roleRaw.asStringOrNull()?.trim()?.lowercase()
                            ?: throw fail(
                                ProfileErrorCode.CAMERA_ROLE_INVALID,
                                "$label.role 必须是字符串",
                                "$label.role",
                            )
                        if (parsed !in ProfileSource.Camera.ROLES) {
                            throw fail(
                                ProfileErrorCode.CAMERA_ROLE_INVALID,
                                "$label.role \"$parsed\" 不合法（支持：${ProfileSource.Camera.ROLES.joinToString(" / ")}）",
                                "$label.role",
                            )
                        }
                        parsed
                    }
                    ProfileSource.Camera(
                        role = role,
                        fps = optionalPositiveNumber(
                            raw = source["fps"],
                            field = "$label.fps",
                            code = ProfileErrorCode.CAMERA_FPS_INVALID,
                            unit = " fps",
                        ),
                    )
                }

                else -> throw fail(
                    ProfileErrorCode.UNKNOWN_SOURCE_TYPE,
                    "$label.type \"$type\" 未知（支持：${SUPPORTED_SOURCE_TYPES.joinToString(", ")}）",
                    "$label.type",
                )
            }
        }

        private fun requiredStringList(raw: JsonValue?, field: String, code: ProfileErrorCode): List<String> {
            val array = raw?.asArrayOrNull()
                ?: throw fail(code, "$field 必须是字符串数组", field)
            if (array.isEmpty()) {
                throw fail(code, "$field 不能为空", field)
            }
            val out = ArrayList<String>(array.size)
            for ((index, item) in array.withIndex()) {
                val value = item.asStringOrNull()?.trim()
                if (value.isNullOrEmpty()) {
                    throw fail(code, "$field[$index] 必须是非空字符串", field)
                }
                out.add(value)
            }
            return out
        }

        private fun optionalPositiveNumber(
            raw: JsonValue?,
            field: String,
            code: ProfileErrorCode,
            unit: String = "",
        ): Double? {
            if (raw == null || raw is JsonValue.Null) return null
            val value = raw.asDoubleOrNull()
                ?: throw fail(code, "$field 必须是数字", field)
            if (!value.isFinite() || value <= 0.0) {
                throw fail(code, "$field 必须大于 0（当前 $value$unit）", field)
            }
            return value
        }

        private fun optionalBoolean(
            raw: JsonValue?,
            field: String,
            code: ProfileErrorCode,
            default: Boolean,
        ): Boolean {
            if (raw == null || raw is JsonValue.Null) return default
            return raw.asBooleanOrNull()
                ?: throw fail(code, "$field 必须是布尔值", field)
        }

        private fun fail(code: ProfileErrorCode, message: String, field: String? = null): ProfileValidationException =
            ProfileValidationException(ProfileError(code, message, field))
    }
}

/** profile 中的一个数据源声明。类型即 JSON 的 sources[].type。 */
sealed class ProfileSource {

    abstract val type: String

    abstract fun toJson(): JsonValue

    /** IMU：sensors 为稳定通道键（如 accel / gyro / rotation_vector），rate_hz 可选。 */
    data class Imu(
        val sensors: List<String>,
        val rateHz: Double? = null,
    ) : ProfileSource() {
        override val type: String get() = TYPE
        override fun toJson(): JsonValue = JsonValue.obj(
            "type" to JsonValue.of(TYPE),
            "sensors" to JsonValue.arrOfStrings(sensors),
            "rate_hz" to (rateHz?.let { JsonValue.of(it) } ?: JsonValue.Null),
        )

        companion object {
            const val TYPE = "imu"
        }
    }

    /** 环境传感器：channels 为通道键（如 light / pressure / proximity），rate_hz 可选。 */
    data class Environment(
        val channels: List<String>,
        val rateHz: Double? = null,
    ) : ProfileSource() {
        override val type: String get() = TYPE
        override fun toJson(): JsonValue = JsonValue.obj(
            "type" to JsonValue.of(TYPE),
            "channels" to JsonValue.arrOfStrings(channels),
            "rate_hz" to (rateHz?.let { JsonValue.of(it) } ?: JsonValue.Null),
        )

        companion object {
            const val TYPE = "environment"
        }
    }

    /**
     * GNSS：raw = 是否录制 GnssMeasurements 原始观测，nmea = 是否录制 NMEA。
     * 定位结果（Location）总是随 gnss 源开启，由采集引擎决定。
     */
    data class Gnss(
        val raw: Boolean = true,
        val nmea: Boolean = false,
    ) : ProfileSource() {
        override val type: String get() = TYPE
        override fun toJson(): JsonValue = JsonValue.obj(
            "type" to JsonValue.of(TYPE),
            "raw" to JsonValue.of(raw),
            "nmea" to JsonValue.of(nmea),
        )

        companion object {
            const val TYPE = "gnss"
        }
    }

    /** 相机：role 为 front / back / external / any（具体 cameraId 留到运行时按能力解析），fps 可选。 */
    data class Camera(
        val role: String = ROLE_BACK,
        val fps: Double? = null,
    ) : ProfileSource() {
        override val type: String get() = TYPE
        override fun toJson(): JsonValue = JsonValue.obj(
            "type" to JsonValue.of(TYPE),
            "role" to JsonValue.of(role),
            "fps" to (fps?.let { JsonValue.of(it) } ?: JsonValue.Null),
        )

        companion object {
            const val TYPE = "camera"
            const val ROLE_FRONT = "front"
            const val ROLE_BACK = "back"
            const val ROLE_EXTERNAL = "external"
            const val ROLE_ANY = "any"

            /** 已知相机角色；未知角色在解析阶段报错，避免采集时才发现配置错误。 */
            val ROLES = listOf(ROLE_FRONT, ROLE_BACK, ROLE_EXTERNAL, ROLE_ANY)
        }
    }
}

/** profile 的 post 处理声明；本阶段只解析与保留，不在采集流程中执行。 */
data class ProfilePostStep(
    val type: String,
    val report: Boolean = false,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "type" to JsonValue.of(type),
        "report" to JsonValue.of(report),
    )

    companion object {
        const val TYPE_QUALITY = "quality"
    }
}

/** profile 解析失败原因。message 面向用户/开发者，field 指向出错字段（如 sources[0].type）。 */
data class ProfileError(
    val code: ProfileErrorCode,
    val message: String,
    val field: String? = null,
)

enum class ProfileErrorCode {
    EMPTY_INPUT,
    INVALID_JSON,
    ROOT_NOT_OBJECT,
    SCHEMA_MISSING,
    SCHEMA_UNSUPPORTED,
    ID_MISSING,
    ID_INVALID,
    NAME_MISSING,
    DESCRIPTION_INVALID,
    DURATION_INVALID,
    SOURCES_MISSING,
    SOURCES_EMPTY,
    SOURCE_NOT_OBJECT,
    SOURCE_TYPE_MISSING,
    UNKNOWN_SOURCE_TYPE,
    IMU_SENSORS_INVALID,
    IMU_RATE_INVALID,
    ENVIRONMENT_CHANNELS_INVALID,
    ENVIRONMENT_RATE_INVALID,
    GNSS_OPTION_INVALID,
    CAMERA_ROLE_INVALID,
    CAMERA_FPS_INVALID,
    POST_INVALID,

    /** 仅由 [RecordingProfileAssets] 使用：内置 asset 读取失败。 */
    ASSET_READ_FAILED,
}

/** parse 的返回值：显式成功 / 失败，调用方不允许忽略错误。 */
sealed class ProfileParseResult {

    data class Success(val profile: RecordingProfile) : ProfileParseResult()

    data class Failure(val error: ProfileError) : ProfileParseResult()

    fun profileOrNull(): RecordingProfile? = (this as? Success)?.profile

    fun errorOrNull(): ProfileError? = (this as? Failure)?.error
}

/** 内部校验异常：只在解析器内部使用，不会泄漏给调用方。 */
internal class ProfileValidationException(val error: ProfileError) : Exception(error.message)
