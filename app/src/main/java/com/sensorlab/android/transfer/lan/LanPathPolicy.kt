package com.sensorlab.android.transfer.lan

import java.io.File

/**
 * 数据集 ID / 路径白名单（纯 Kotlin，可 JVM 单测）。
 *
 * 安全目标：局域网请求只能下载 App 自己生成的会话/标定数据集，且 ZIP 条目不能逃出
 * `{dataset_id}/` 前缀。任何包含 **../、绝对路径、盘符、URL 编码、符号链接逃逸** 的路径
 * 都必须被拒绝，而不是“规范化后放行”。
 */
object LanPathPolicy {

    /** SessionStorage.newSessionId()：S_yyyyMMdd_HHmmss_SSS（UTC）。 */
    private val SESSION_ID = Regex("^S_[0-9]{8}_[0-9]{6}_[0-9]{3}$")

    /** CalibStorage.newDatasetId()：DS_yyyyMMdd_HHmmss，撞名时追加 _2、_3…。 */
    private val CALIBRATION_ID = Regex("^DS_[0-9]{8}_[0-9]{6}(_[0-9]{1,4})?$")

    fun isValidSessionId(id: String?): Boolean = id != null && SESSION_ID.matches(id)

    fun isValidCalibrationId(id: String?): Boolean = id != null && CALIBRATION_ID.matches(id)

    /** 数据集 ID 白名单：只接受 App 生成的会话/标定目录名。 */
    fun isValidDatasetId(id: String?): Boolean = isValidSessionId(id) || isValidCalibrationId(id)

    /**
     * 在 [root] 下解析一个数据集目录。
     *
     * 只有同时满足以下条件才返回非 null：
     *  - 名字通过 ID 白名单；
     *  - 是 root 的直接子目录；
     *  - canonical 路径仍在 root 内（防止符号链接/挂载点逃逸）。
     */
    fun resolveDatasetDir(root: File?, id: String?): File? {
        if (root == null || id == null || !isValidDatasetId(id)) return null
        val rootCanonical = try {
            root.canonicalFile
        } catch (t: Throwable) {
            return null
        }
        if (!rootCanonical.isDirectory) return null
        val candidate = File(rootCanonical, id)
        val canonical = try {
            candidate.canonicalFile
        } catch (t: Throwable) {
            return null
        }
        if (canonical.parentFile != rootCanonical) return null
        return canonical.takeIf { it.isDirectory }
    }

    /**
     * 构造 ZIP 条目名：`{datasetId}/{relativePath}`。
     *
     * relativePath 必须是数据集目录内的相对路径；返回 null 表示拒绝（调用方跳过该条目）。
     */
    fun zipEntryName(datasetId: String?, relativePath: String?): String? {
        if (!isValidDatasetId(datasetId) || relativePath == null) return null
        val rel = relativePath.replace('\\', '/')
        if (rel.isEmpty() || rel.startsWith("/")) return null
        if (rel.contains(':') || rel.contains('\u0000')) return null
        val parts = rel.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return datasetId + "/" + rel
    }

    /** 仅判断相对路径本身是否安全（不绑定具体 datasetId，测试/日志用）。 */
    fun isSafeRelativePath(relativePath: String?): Boolean {
        if (relativePath == null) return false
        val rel = relativePath.replace('\\', '/')
        if (rel.isEmpty() || rel.startsWith("/") || rel.contains(':') || rel.contains('\u0000')) return false
        return rel.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }
}
