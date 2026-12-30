package com.sensorlab.android.core.recording

import android.content.Context
import com.sensorlab.android.core.util.Logx

/**
 * 内置采集 profile 的只读访问器（assets/profiles/ 目录下的 .json 文件）。
 *
 * 本类只负责把 asset 文本读出来并交给纯函数 [RecordingProfile.parse]；解析逻辑与 Android 无关，
 * 由 JVM 单测覆盖。P0 阶段不接入采集页 UI，仅提供“只读支持”给后续 Profile 选择器使用。
 */
object RecordingProfileAssets {

    private const val TAG = "RecordingProfileAssets"

    /** assets 下的 profile 目录。 */
    const val ASSET_DIR = "profiles"

    private const val JSON_SUFFIX = ".json"

    /** 列出内置 profile 的 asset 文件名（如 quick_imu.json），按名称排序；读取失败返回空列表。 */
    fun listAssetNames(context: Context): List<String> = try {
        context.assets.list(ASSET_DIR)
            ?.filter { it.endsWith(JSON_SUFFIX, ignoreCase = true) }
            ?.sorted()
            ?: emptyList()
    } catch (t: Throwable) {
        Logx.w(TAG, "list assets failed", t)
        emptyList()
    }

    /**
     * 读取并解析一个内置 profile。
     *
     * 失败路径全部显式返回 [ProfileParseResult.Failure]：asset 不存在 / 读取失败 -> ASSET_READ_FAILED，
     * JSON 非法或字段缺失 -> 对应的 [ProfileErrorCode]。
     */
    fun load(context: Context, assetName: String): ProfileParseResult {
        val safeName = assetName.substringAfterLast('/')
        if (!safeName.endsWith(JSON_SUFFIX, ignoreCase = true)) {
            return ProfileParseResult.Failure(
                ProfileError(
                    code = ProfileErrorCode.ASSET_READ_FAILED,
                    message = "内置 profile 文件名必须以 .json 结尾：$assetName",
                )
            )
        }
        val text = try {
            context.assets.open("$ASSET_DIR/$safeName").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (t: Throwable) {
            Logx.w(TAG, "open asset failed: $safeName", t)
            return ProfileParseResult.Failure(
                ProfileError(
                    code = ProfileErrorCode.ASSET_READ_FAILED,
                    message = "读取内置 profile 失败：$safeName（${t.javaClass.simpleName}: ${t.message}）",
                )
            )
        }
        return RecordingProfile.parse(text)
    }

    /**
     * 读取 assets/profiles 下全部内置 profile。
     *
     * 返回 (asset 文件名, 解析结果) 列表；失败项保留在列表里而不是静默跳过，便于 UI/日志暴露坏配置。
     */
    fun loadAll(context: Context): List<Pair<String, ProfileParseResult>> =
        listAssetNames(context).map { name -> name to load(context, name) }
}
