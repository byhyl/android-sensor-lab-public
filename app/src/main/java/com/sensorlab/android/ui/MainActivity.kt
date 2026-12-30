package com.sensorlab.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.ui.theme.AppAppearance
import com.sensorlab.android.ui.theme.AppearanceSettings
import com.sensorlab.android.ui.theme.LocalAppearanceSettings
import com.sensorlab.android.ui.theme.AndroidSensorLabTheme

/**
 * Single activity host. Configuration changes (rotation, font scale, dark mode) recreate the
 * activity, therefore every acquisition component lives in the Application scope and screens use
 * rememberSaveable only for UI state.
 *
 * The activity is edge-to-edge; the shell applies status/navigation bar insets itself so that the
 * instrument chrome can use the full height on gesture-navigation devices.
 */
class MainActivity : ComponentActivity() {

    companion object {
        /** Optional deep link: adb shell am start -n com.sensorlab.android/.ui.MainActivity --es screen hardware */
        const val EXTRA_SCREEN = "screen"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        val preferences = getSharedPreferences("appearance", MODE_PRIVATE)
        setContent {
            var appearance by remember {
                val value = preferences.getString("mode", null)
                mutableStateOf(AppAppearance.entries.firstOrNull { it.name == value } ?: AppAppearance.SYSTEM)
            }
            val dark = when (appearance) {
                AppAppearance.SYSTEM -> isSystemInDarkTheme()
                AppAppearance.LIGHT -> false
                AppAppearance.DARK -> true
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val settings = AppearanceSettings(appearance) { selected ->
                appearance = selected
                preferences.edit().putString("mode", selected.name).apply()
            }
            AndroidSensorLabTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalAppearanceSettings provides settings) {
                    Surface(Modifier.fillMaxSize()) {
                        LabRoot(initialScreen = intent?.getStringExtra(EXTRA_SCREEN))
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        // Deep link while the activity is alive: recreate so the shell picks the new destination.
        if (intent.getStringExtra(EXTRA_SCREEN) != null) {
            recreate()
        }
    }

    override fun onStop() {
        super.onStop()
        // V1.0 is a foreground-only recorder: leaving the app stops the session explicitly.
        // A configuration change is not "leaving" the app.
        if (!isChangingConfigurations) {
            SensorLabApplication.from(this).recordingEngine.stopForForegroundLoss()
        }
    }
}
