package com.sensorlab.android.transfer.lan

import com.sensorlab.android.core.util.JsonValue

/**
 * B 通道「局域网传输」MVP v1 的协议契约与 JSON 构造。
 *
 * 契约文档：sensorlab_platform/shared/LAN_PROTOCOL.md（schema = sensorlab.lan/v1）。
 * 本文件为纯 Kotlin（只依赖项目自带 JsonValue），可 JVM 单测，不 import android.*。
 */
object LanProtocol {

    /** 协议 schema；不兼容变更升 v2，PC 侧按 major 拒绝未知版本。 */
    const val SCHEMA = "sensorlab.lan/v1"

    /** 默认端口；实际端口可能因冲突顺延，UI/通知必须显示真实值。 */
    const val DEFAULT_PORT = 8787

    /** 端口冲突时向后顺延尝试的次数。 */
    const val MAX_PORT_ATTEMPTS = 20

    /** /api/datasets 单次最多返回的数据集数量，避免超大目录拖垮列表请求。 */
    const val MAX_DATASETS = 200

    /** 鉴权请求头。 */
    const val TOKEN_HEADER = "X-SensorLab-Token"

    /** 访问码位数（6 位十进制，允许前导 0）。 */
    const val TOKEN_DIGITS = 6

    const val INFO_PATH = "/api/info"
    const val DATASETS_PATH = "/api/datasets"
    const val DATASET_PATH_PREFIX = "/api/datasets/"
    const val ZIP_SUFFIX = ".zip"

    const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    const val ZIP_CONTENT_TYPE = "application/zip"
    const val PLATFORM = "android"

    /** GET /api/info 响应（无需鉴权）。 */
    fun infoJson(device: String, appVersion: String, port: Int): String = JsonValue.obj(
        "schema" to JsonValue.of(SCHEMA),
        "device" to JsonValue.of(device),
        "app_version" to JsonValue.of(appVersion),
        "port" to JsonValue.of(port),
        "platform" to JsonValue.of(PLATFORM),
    ).toJsonString(pretty = false)

    /** GET /api/datasets 响应。 */
    fun datasetsJson(datasets: List<LanDatasetInfo>): String = JsonValue.obj(
        "schema" to JsonValue.of(SCHEMA),
        "datasets" to JsonValue.arr(datasets.map { it.toJson() }),
    ).toJsonString(pretty = false)

    /** 错误响应体：{"error":"unauthorized"} 等。 */
    fun errorJson(error: String): String =
        JsonValue.obj("error" to JsonValue.of(error)).toJsonString(pretty = false)
}
