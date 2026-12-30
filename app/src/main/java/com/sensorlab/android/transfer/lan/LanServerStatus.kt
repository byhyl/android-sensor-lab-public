package com.sensorlab.android.transfer.lan

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 暴露给 UI 的局域网服务状态快照。
 *  - running/starting：服务是否可用；
 *  - ipAddress/port：PC 需要输入的地址（端口可能因冲突顺延，UI 必须显示实际值）；
 *  - token：6 位访问码，服务停止即清空（停止后 token 立即失效）；
 *  - datasetCount：最近一次扫描到的可下载数据集数量；
 *  - error：启动/运行失败的可读原因。
 */
data class LanServerState(
    val running: Boolean = false,
    val starting: Boolean = false,
    val ipAddress: String? = null,
    val port: Int = LanProtocol.DEFAULT_PORT,
    val token: String? = null,
    val datasetCount: Int = 0,
    val error: String? = null,
) {
    val active: Boolean get() = running || starting

    val accessUrl: String?
        get() = if (running) ipAddress?.let { "http://" + it + ":" + port } else null

    /** 仅运行中才显示访问码；停止后 token 不可再用于鉴权。 */
    val accessCode: String? get() = if (running) token else null
}

/**
 * 单例状态（进程内唯一）。由 [LanTransferService] 写入、由 UI 通过 StateFlow 观察；
 * 纯 Kotlin（只依赖 kotlinx-coroutines），可在 JVM 单测里直接验证状态迁移。
 */
object LanServerStatus {

    private val _state = MutableStateFlow(LanServerState())
    val state: StateFlow<LanServerState> = _state.asStateFlow()

    fun snapshot(): LanServerState = _state.value

    fun markStarting() {
        _state.value = LanServerState(starting = true)
    }

    fun markRunning(ipAddress: String?, port: Int, token: String, datasetCount: Int) {
        _state.value = LanServerState(
            running = true,
            starting = false,
            ipAddress = ipAddress,
            port = port,
            token = token,
            datasetCount = datasetCount.coerceAtLeast(0),
        )
    }

    fun updateDatasetCount(count: Int) {
        _state.value = _state.value.copy(datasetCount = count.coerceAtLeast(0))
    }

    fun markError(message: String) {
        _state.value = LanServerState(error = message)
    }

    fun markStopped() {
        _state.value = LanServerState()
    }

    internal fun resetForTest() {
        _state.value = LanServerState()
    }
}
