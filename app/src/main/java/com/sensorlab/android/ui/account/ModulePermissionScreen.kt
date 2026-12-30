package com.sensorlab.android.ui.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.sensorlab.android.account.AccountManager
import com.sensorlab.android.account.ApiException
import com.sensorlab.android.account.ModuleRequest
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.launch

private val modules = listOf("core", "calibration", "quality", "reports", "ins_fusion", "gnss_ppk")

@Composable
internal fun ModulePermissionScreen(
    requestedModule: String?,
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = AccountManager.state
    var items by remember(state.user?.id) { mutableStateOf<List<ModuleRequest>?>(null) }
    var selection by remember(requestedModule, state.user?.id) { mutableStateOf(setOfNotNull(requestedModule)) }
    var purpose by remember(state.user?.id) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun update(refreshLicense: Boolean = false, action: suspend () -> Unit = {}) {
        if (busy) return
        busy = true
        error = null
        try {
            action()
            if (refreshLicense) AccountManager.refresh(context)
            items = AccountManager.moduleRequests()
        } catch (failure: ApiException) {
            error = failure.message
        } finally {
            busy = false
        }
    }

    BackHandler(onBack = onBack)
    LaunchedEffect(state.user?.id) {
        if (state.signedIn) update(refreshLicense = true)
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Space.gutter),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        TextButton(onClick = onBack) { Text("返回") }
        Text("模块权限", style = MaterialTheme.typography.headlineSmall)
        if (!state.signedIn) {
            Text("请先登录普通用户账号，再提交模块申请。")
            return@Column
        }
        Text("室内相对轨迹需要组合导航权限，GNSS 融合还需要 GNSS 权限。")
        TextButton(enabled = !busy, onClick = { scope.launch { update(refreshLicense = true) } }) {
            Text(if (busy) "处理中…" else "刷新申请及权限")
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val pending = items.orEmpty().filter { it.status == "pending" }.map { it.feature }.toSet()
        val available = modules.filterNot { it in pending || AccountManager.hasFeature(it) }.toSet()
        val selected = selection intersect available
        modules.forEach { module ->
            val granted = AccountManager.hasFeature(module)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = module in selected,
                    enabled = !busy && items != null && module in available,
                    onCheckedChange = { selection = if (it) selection + module else selection - module },
                )
                Text(featureLabel(module) + when {
                    granted -> " · 已授权"
                    module in pending -> " · 待审核"
                    else -> ""
                })
            }
        }
        OutlinedTextField(
            value = purpose,
            onValueChange = { purpose = it.take(500) },
            label = { Text("申请用途") },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(enabled = !busy && items != null && selected.isNotEmpty() && purpose.isNotBlank(), onClick = {
            scope.launch {
                update {
                    AccountManager.submitModuleRequests(selected, purpose.trim())
                    purpose = ""
                    selection = emptySet()
                }
            }
        }) { Text("提交申请") }
        Text("申请记录", style = MaterialTheme.typography.titleMedium)
        if (items?.isEmpty() == true) Text("暂无申请记录")
        items.orEmpty().forEach { item ->
            GlassPanel {
                val status = when (item.status) {
                    "pending" -> "待审核"
                    "approved" -> "已通过"
                    "rejected" -> "已拒绝"
                    "withdrawn" -> "已撤回"
                    else -> item.status
                }
                Text("${featureLabel(item.feature)} · $status")
                Text(item.purpose)
                item.reason?.takeIf { it.isNotBlank() }?.let { Text(it) }
                if (item.status == "pending") {
                    TextButton(enabled = !busy, onClick = {
                        scope.launch { update { AccountManager.withdrawModuleRequest(item.id) } }
                    }) { Text("撤回申请") }
                }
            }
        }
    }
}
