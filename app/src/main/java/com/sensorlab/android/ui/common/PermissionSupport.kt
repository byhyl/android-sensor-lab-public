package com.sensorlab.android.ui.common

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Result of a runtime permission request; re-evaluates when the screen resumes. */
class PermissionRequester(
    val granted: Boolean,
    val request: () -> Unit,
)

@Composable
fun rememberPermissionRequester(vararg permissions: String): PermissionRequester {
    val context = LocalContext.current
    var granted by remember(permissions.toList()) { mutableStateOf(allGranted(context, permissions)) }
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        granted = permissions.all { result[it] == true } || allGranted(context, permissions)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted = allGranted(context, permissions)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permissionArray: Array<String> = Array(permissions.size) { permissions[it] }
    return PermissionRequester(granted) { launcher.launch(permissionArray) }
}

private fun allGranted(context: Context, permissions: Array<out String>): Boolean =
    permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
