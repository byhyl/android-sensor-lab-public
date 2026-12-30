package com.sensorlab.android.ui.account

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

@android.annotation.SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun AdminConsole(base: String, modifier: Modifier = Modifier, onBack: () -> Unit) {
    val console = Uri.parse(base.trimEnd('/') + "/admin/")
    Column(modifier.fillMaxSize()) {
        TextButton(onClick = onBack) { Text("返回账号") }
        AndroidView(
            modifier = Modifier.weight(1f),
            factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val target = request.url
                            return target.scheme != "https" || target.host != console.host ||
                                target.port != console.port || target.userInfo != null ||
                                target.path?.startsWith(console.path.orEmpty()) != true
                        }
                    }
                    if (console.scheme == "https" && !console.host.isNullOrBlank() && console.userInfo == null) {
                        loadUrl(console.toString())
                    }
                }
            },
            onRelease = { view -> view.stopLoading(); view.destroy() },
        )
    }
}
