package com.sensorlab.android.sensor.gnss

import com.sensorlab.android.core.util.JsonValue

/**
 * 离线底图包清单（basemap.json，schema = sensorlab.basemap/v1）的纯 Kotlin 解析与校验。
 *
 * 只用工程内自研的 [JsonValue]（无 Gson/Moshi 依赖），可 JVM 单测；不读取文件、不联网，
 * 输入是 zip 内 basemap.json 的文本，输出是瓦片规格或**用户可读的中文失败原因**。
 *
 * 校验策略（宁严勿松，避免坏包进入私有目录）：
 *  - schema 必须精确等于 [SCHEMA]；
 *  - tiles 非空且不超过 [MAX_TILES]；
 *  - 每个瓦片 file 只能是根目录内的单个 .png 文件名（禁止子目录 / 绝对路径 / ".." 穿越）；
 *  - 经纬度必须有限，且 west < east、south < north、范围在地理合法区间内。
 */
object BasemapManifest {

    /** 冻结的底图包 schema（见 PHASE2_CONTRACTS.md 第 4 节）。 */
    const val SCHEMA: String = "sensorlab.basemap/v1"

    /** 清单文件名（zip 根目录）。 */
    const val MANIFEST_FILE: String = "basemap.json"

    /** 瓦片数量上限（防止异常 zip 拖垮 UI/内存）。 */
    const val MAX_TILES: Int = 512

    /** basemap.json 体积上限（字节），由 Store 在读取时执行。 */
    const val MAX_MANIFEST_BYTES: Int = 1_048_576

    /** label 字段最大长度（字符），超出截断而不是报错。 */
    const val MAX_LABEL_LENGTH: Int = 60

    /** 缺省 label（清单里 label 为空时使用，不伪造具体地点名）。 */
    const val DEFAULT_LABEL: String = "未命名底图"

    private const val MAX_FILE_NAME_LENGTH = 120

    private val SAFE_FILE_NAME = Regex("^[A-Za-z0-9._-]+$")

    /** 单个瓦片规格（file 为 zip 根目录内的文件名，经纬度范围由清单给出）。 */
    data class TileSpec(
        val file: String,
        val westLonDeg: Double,
        val southLatDeg: Double,
        val eastLonDeg: Double,
        val northLatDeg: Double,
    )

    /** 解析结果：成功带 label + 瓦片列表；失败带中文原因。 */
    sealed class Result {
        data class Ok(val label: String, val tiles: List<TileSpec>) : Result()

        data class Failure(val messageZh: String) : Result()
    }

    /** 解析并校验 basemap.json 文本。任何异常都收敛为 [Result.Failure]，不向上抛。 */
    fun parse(jsonText: String): Result {
        if (jsonText.isBlank()) {
            return Result.Failure("basemap.json 内容为空：需要 $SCHEMA 格式的 JSON 清单。")
        }
        val root = try {
            JsonValue.parse(jsonText)
        } catch (t: Throwable) {
            return Result.Failure("basemap.json 不是合法 JSON：" + (t.message ?: t.javaClass.simpleName))
        }
        val rootObject = root.asObjectOrNull()
            ?: return Result.Failure("basemap.json 顶层必须是 JSON 对象（当前是 " + root.javaClass.simpleName + "）。")

        val schemaValue = rootObject["schema"]
            ?: return Result.Failure("缺少 schema 字段：需要 \"$SCHEMA\"。")
        val schema = schemaValue.asStringOrNull()
            ?: return Result.Failure("schema 字段必须是字符串：需要 \"$SCHEMA\"。")
        if (schema != SCHEMA) {
            return Result.Failure("不支持的底图格式：schema=\"" + schema + "\"，需要 \"$SCHEMA\"。")
        }

        val label = rootObject["label"]
            ?.asStringOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_LABEL_LENGTH)
            ?: DEFAULT_LABEL

        val tilesValue = rootObject["tiles"]
            ?: return Result.Failure("缺少 tiles 数组：至少需要 1 个 PNG 瓦片。")
        val tilesJson = tilesValue.asArrayOrNull()
            ?: return Result.Failure("tiles 字段必须是数组。")
        if (tilesJson.isEmpty()) {
            return Result.Failure("tiles 数组为空：至少需要 1 个 PNG 瓦片。")
        }
        if (tilesJson.size > MAX_TILES) {
            return Result.Failure("瓦片数量过多（" + tilesJson.size + " 个，上限 $MAX_TILES 个）。")
        }

        val tiles = ArrayList<TileSpec>(tilesJson.size)
        for (index in tilesJson.indices) {
            val tag = "tiles[" + (index + 1) + "]"
            val tileValue = tilesJson[index]
            val tileObject = tileValue.asObjectOrNull()
                ?: return Result.Failure(tag + " 必须是 JSON 对象。")

            val fileRaw = tileObject["file"]
                ?: return Result.Failure(tag + " 缺少 file 字段（PNG 文件名）。")
            val file = fileRaw.asStringOrNull()?.trim()
                ?: return Result.Failure(tag + ".file 必须是字符串（PNG 文件名）。")
            val fileError = validateFileName(file)
            if (fileError != null) return Result.Failure(tag + ".file " + fileError)

            val west = readFinite(tileObject, "west") ?: return Result.Failure(tag + ".west 缺失或不是有限数值。")
            val south = readFinite(tileObject, "south") ?: return Result.Failure(tag + ".south 缺失或不是有限数值。")
            val east = readFinite(tileObject, "east") ?: return Result.Failure(tag + ".east 缺失或不是有限数值。")
            val north = readFinite(tileObject, "north") ?: return Result.Failure(tag + ".north 缺失或不是有限数值。")

            if (west >= east) {
                return Result.Failure(tag + " 经度范围无效：west(" + west + ") 必须小于 east(" + east + ")。")
            }
            if (south >= north) {
                return Result.Failure(tag + " 纬度范围无效：south(" + south + ") 必须小于 north(" + north + ")。")
            }
            if (west < -180.0 || east > 180.0) {
                return Result.Failure(tag + " 经度超出 [-180, 180]：west=" + west + ", east=" + east + "。")
            }
            if (south < -90.0 || north > 90.0) {
                return Result.Failure(tag + " 纬度超出 [-90, 90]：south=" + south + ", north=" + north + "。")
            }
            tiles += TileSpec(file, west, south, east, north)
        }
        return Result.Ok(label = label, tiles = tiles)
    }

    /**
     * 校验瓦片文件名（zip 内根目录条目名）。
     *
     * @return null 表示合法；否则返回中文原因。
     */
    fun validateFileName(file: String): String? {
        if (file.isEmpty()) return "不能为空。"
        if (file.length > MAX_FILE_NAME_LENGTH) return "文件名过长（上限 $MAX_FILE_NAME_LENGTH 字符）。"
        if (file.contains('/') || file.contains('\\')) {
            return "不允许包含路径分隔符：瓦片必须与 basemap.json 同处压缩包根目录（当前 \"" + file + "\"）。"
        }
        if (file == "." || file == ".." || file.contains("..")) {
            return "不允许出现 \"..\"（当前 \"" + file + "\"）。"
        }
        if (!SAFE_FILE_NAME.matches(file)) {
            return "只允许字母 / 数字 / 下划线 / 短横 / 点（当前 \"" + file + "\"）。"
        }
        if (!file.endsWith(".png", ignoreCase = true)) {
            return "必须是 .png 文件（当前 \"" + file + "\"）。"
        }
        return null
    }

    /** PNG 文件头校验（8 字节签名 89 50 4E 47 0D 0A 1A 0A）；[header] 可以是完整文件或前 8 字节。 */
    fun isPngHeader(header: ByteArray): Boolean {
        if (header.size < PNG_SIGNATURE.size) return false
        for (index in PNG_SIGNATURE.indices) {
            if (header[index] != PNG_SIGNATURE[index]) return false
        }
        return true
    }

    private val PNG_SIGNATURE: ByteArray = byteArrayOf(
        0x89.toByte(),
        0x50,
        0x4E,
        0x47,
        0x0D,
        0x0A,
        0x1A,
        0x0A,
    )

    private fun readFinite(objectValue: Map<String, JsonValue>, key: String): Double? {
        val doubleValue = objectValue[key]?.asDoubleOrNull() ?: return null
        return if (doubleValue.isFinite()) doubleValue else null
    }
}
