package com.sensorlab.android.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.sensorlab.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

private const val MAX_APK_BYTES = 200L * 1024 * 1024
private const val MAX_MANIFEST_BYTES = 64 * 1024

internal data class UpdateRelease(val code: Long, val name: String, val apk: URI, val sha256: String)

internal fun secureUpdateUri(value: String): URI = URI(value).also {
    require(it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null) {
        "更新服务必须使用有效的 HTTPS 地址"
    }
}

internal fun readUpdateRelease(json: String, installed: Long): UpdateRelease? {
    val body = JSONObject(json)
    require(body.getString("channel") == "online") { "更新渠道不匹配" }
    val code = body.getLong("versionCode")
    if (code <= installed) return null
    val sha = body.getString("sha256")
    require(sha.matches(Regex("[0-9a-fA-F]{64}"))) { "更新清单缺少有效的 SHA-256" }
    return UpdateRelease(code, body.getString("versionName"), secureUpdateUri(body.getString("apkUrl")), sha)
}

private inline fun <T> readHttps(uri: URI, action: (HttpsURLConnection) -> T): T {
    val connection = uri.toURL().openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        check(connection.responseCode == 200) { "更新服务器返回 HTTP ${connection.responseCode}" }
        return action(connection)
    } finally {
        connection.disconnect()
    }
}

private fun checkForUpdate(): UpdateRelease? {
    check(BuildConfig.UPDATE_MANIFEST_URL.isNotBlank()) { "此安装包尚未配置更新服务器" }
    return readHttps(secureUpdateUri(BuildConfig.UPDATE_MANIFEST_URL)) { cn ->
        cn.inputStream.use {
            val result = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                check(result.size() + count <= MAX_MANIFEST_BYTES) { "更新清单过大" }
                result.write(buffer, 0, count)
            }
            readUpdateRelease(result.toString(Charsets.UTF_8.name()), BuildConfig.VERSION_CODE.toLong())
        }
    }
}

@Suppress("DEPRECATION")
private fun verifyArchive(context: Context, file: File, release: UpdateRelease) {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: error("无法读取 APK")
    val installed = pm.getPackageInfo(context.packageName, flags)
    fun signers(info: android.content.pm.PackageInfo) =
        (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)
            ?.toSet().orEmpty()
    val code = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
    check(archive.packageName == installed.packageName && code == release.code &&
        archive.versionName?.endsWith("-online") == true) { "APK 包名、版本或渠道不匹配" }
    check(signers(installed).isNotEmpty() && signers(archive) == signers(installed)) { "APK 与当前安装包签名不同" }
}

private suspend fun download(context: Context, release: UpdateRelease, progress: (Int?) -> Unit): File {
    val parent = File(context.cacheDir, "updates")
    check(parent.isDirectory || parent.mkdirs()) { "无法创建更新缓存" }
    parent.listFiles()?.filter { it.name.startsWith("update-") && it.extension == "apk" }
        ?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }
        ?.forEach { it.delete() }
    val file = File.createTempFile("update-", ".apk", parent)
    val jobContext = currentCoroutineContext()
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        readHttps(release.apk) { cn ->
            val total = cn.getHeaderFieldLong("Content-Length", -1)
            check(total <= MAX_APK_BYTES) { "更新文件过大" }
            cn.inputStream.use { input ->
                file.outputStream().use { out ->
                    var bytes = 0L
                    var previous = -1
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        jobContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        bytes += n
                        if (bytes > MAX_APK_BYTES) throw IOException("更新文件过大")
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        if (total > 0) {
                            val next = (bytes * 100 / total).toInt().coerceAtMost(99)
                            if (previous != next) progress(next)
                            previous = next
                        }
                    }
                    check(total < 0 || bytes == total) { "更新下载不完整" }
                }
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(hash.equals(release.sha256, ignoreCase = true)) { "APK 完整性校验失败" }
        verifyArchive(context, file, release)
        jobContext.ensureActive()
        return file
    } catch (error: Exception) {
        file.delete()
        throw error
    }
}

private fun requestInstall(context: Context, file: File): String {
    check(file.isFile) { "安装包已被清理，请重新下载" }
    if (!context.packageManager.canRequestPackageInstalls()) {
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
        return "允许从此应用安装后，返回这里点击「安装更新」。"
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    return "请在系统安装器中确认更新。"
}

@Composable
fun UpdateCard() {
    if (!BuildConfig.ACCOUNT_ENABLED) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("当前版本 ${BuildConfig.VERSION_NAME}") }
    var release by remember { mutableStateOf<UpdateRelease?>(null) }
    var file by remember { mutableStateOf<File?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    val progress = remember { kotlinx.coroutines.flow.MutableStateFlow<Int?>(null) }
    val percent by progress.collectAsState()
    val configured = BuildConfig.UPDATE_MANIFEST_URL.isNotBlank()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("应用更新", style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    !configured -> "此安装包尚未配置 HTTPS 更新服务"
                    task != null && percent != null -> "正在下载 · ${percent}%"
                    else -> message
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (task != null) {
                Button(onClick = { task?.cancel() }) { Text("取消") }
            } else {
                Button(enabled = configured, onClick = {
                    progress.value = null
                    task = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val candidate = release
                            val downloaded = file
                            when {
                                downloaded != null && downloaded.isFile -> message = requestInstall(context, downloaded)
                                candidate != null -> {
                                    message = "正在下载更新…"
                                    file = withContext(Dispatchers.IO) { download(context, candidate) { progress.value = it } }
                                    message = "更新已校验，可以安装。"
                                }
                                else -> {
                                    message = "正在检查更新…"
                                    release = withContext(Dispatchers.IO) { checkForUpdate() }
                                    message = release?.let { "发现新版 ${it.name}" } ?: "已是最新版本"
                                }
                            }
                        } catch (e: CancellationException) {
                            message = "已取消"
                            throw e
                        } catch (e: Exception) {
                            message = e.message ?: "更新失败"
                        } finally {
                            task = null
                        }
                    }
                    task?.start()
                }) {
                    Text(when {
                        file?.isFile == true -> "安装更新"
                        release != null -> "下载更新"
                        else -> "检查更新"
                    })
                }
            }
        }
    }
}
