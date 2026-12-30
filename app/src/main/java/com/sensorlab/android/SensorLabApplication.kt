package com.sensorlab.android

import android.app.Application
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.recorder.RecordingEngine

/**
 * Application scoped services. The recording engine must outlive individual activities so that a
 * configuration change (rotation / font scale) never interrupts an acquisition session.
 */
class SensorLabApplication : Application() {

    val recordingEngine: RecordingEngine by lazy { RecordingEngine(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Logx.i("App", "Android Sensor Lab started, sdk=${android.os.Build.VERSION.SDK_INT}")

    }

    companion object {
        @Volatile
        lateinit var instance: SensorLabApplication
            private set

        fun from(context: android.content.Context): SensorLabApplication =
            context.applicationContext as SensorLabApplication
    }
}
