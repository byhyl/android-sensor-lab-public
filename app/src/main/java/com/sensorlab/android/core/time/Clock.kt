package com.sensorlab.android.core.time

import android.os.SystemClock

/**
 * The only place the application reads the system clocks. Injecting a fake implementation keeps the
 * time-base mathematics unit-testable on the JVM.
 */
interface MonotonicClock {
    /** CLOCK_BOOTTIME nanoseconds (includes deep sleep). Same domain as SensorEvent.timestamp. */
    fun elapsedRealtimeNanos(): Long
    /** CLOCK_MONOTONIC nanoseconds; not comparable with [elapsedRealtimeNanos] during suspend. */
    fun nanoTime(): Long
    /** Wall clock milliseconds (can jump). Only used to stamp session start/summary metadata. */
    fun currentTimeMillis(): Long
}

object AndroidClock : MonotonicClock {
    override fun elapsedRealtimeNanos(): Long = SystemClock.elapsedRealtimeNanos()
    override fun nanoTime(): Long = System.nanoTime()
    override fun currentTimeMillis(): Long = System.currentTimeMillis()
}
