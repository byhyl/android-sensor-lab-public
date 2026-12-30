package com.sensorlab.android.sensor.trajectory

import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Foreground pedestrian dead reckoning. Inputs use the same elapsed-realtime clock. */
internal class PedestrianTrack(val mode: Mode, private val stepLengthM: Double) {
    enum class Mode { INDOOR, GNSS_CORRECTED }

    data class Fix(
        val timeNs: Long,
        val utcMillis: Long,
        val lat: Double,
        val lon: Double,
        val accuracyM: Double,
        val magneticDeclinationRad: Double? = null,
    )

    data class Snapshot(
        val track: List<EnuTrackPoint>,
        val gnss: List<EnuTrackPoint>,
        val unanchored: List<EnuTrackPoint>,
        val origin: EnuOrigin?,
        val steps: Int,
        val skippedSteps: Int,
        val rejectedFixes: Int,
        val phase: String,
        val continuous: List<EnuTrackPoint>,
    )

    init { require(stepLengthM in 0.3..1.3) }

    private val track = ArrayDeque<EnuTrackPoint>()
    private val raw = ArrayDeque<EnuTrackPoint>()
    private val unanchored = ArrayDeque<EnuTrackPoint>()
    private val localTimes = ArrayDeque<Long>()
    private var prefix = emptyList<EnuTrackPoint>()
    private var recovering = false
    private val recentPositions = ArrayDeque<Pair<Long, EnuTrackPoint>>()
    private var origin: EnuOrigin? = null
    private var localHeading: Double? = null
    private var magneticDeclinationRad = 0.0
    private var heading = 0.0
    private var headingTime = 0L
    private var headingValid = false
    private var lastStepTime = 0L
    private var lastPositionTime = 0L
    private var lastFix: Fix? = null
    private var lastGnssPoint: EnuTrackPoint? = null
    private var lastWeakFixTime = 0L
    private var steps = 0
    private var skipped = 0
    private var rejected = 0

    fun heading(timeNs: Long, radians: Double) {
        if (timeNs <= headingTime || !radians.isFinite()) return
        if (localHeading == null) localHeading = radians
        heading = radians
        headingTime = timeNs
        headingValid = true
    }

    fun invalidateHeading(timeNs: Long) {
        if (timeNs < headingTime) return
        headingTime = timeNs
        headingValid = false
    }

    fun step(timeNs: Long, utcMillis: Long) {
        if (timeNs <= lastStepTime || timeNs <= lastPositionTime) return
        lastStepTime = timeNs
        val headingAge = timeNs - headingTime
        val fixTime = lastFix?.timeNs
        if (!headingValid || headingAge !in 0L..HEADING_MAX_AGE_NS) {
            skipped++
            return
        }
        val waitingForAnchor = mode == Mode.GNSS_CORRECTED && fixTime == null
        val target = if (waitingForAnchor) unanchored else track
        val bridging = mode == Mode.GNSS_CORRECTED &&
            (fixTime == null || timeNs - fixTime > LIVE_FIX_NS || weakAt(timeNs))
        val previous = target.lastOrNull() ?: EnuTrackPoint(0.0, 0.0, utcMillis = utcMillis, source = "origin")
            .also { append(target, it) }
        val angle = if (mode == Mode.INDOOR || waitingForAnchor) {
            heading - (localHeading ?: heading)
        } else heading + magneticDeclinationRad
        append(target, EnuTrackPoint(
            eastM = previous.eastM + stepLengthM * sin(angle),
            northM = previous.northM + stepLengthM * cos(angle),
            utcMillis = utcMillis,
            source = if (bridging) "pdr_bridge" else "pdr",
        ))
        if (waitingForAnchor) {
            if (localTimes.isEmpty()) localTimes.add(0L)
            if (localTimes.size == CAPACITY) localTimes.removeFirst()
            localTimes.add(timeNs)
        }
        lastPositionTime = timeNs
        if (target === track && mode == Mode.GNSS_CORRECTED) rememberPosition(timeNs, target.last())
        steps++
    }

    fun fix(fix: Fix) {
        if (mode != Mode.GNSS_CORRECTED) return
        val previousFix = lastFix
        if ((previousFix != null && fix.timeNs <= previousFix.timeNs) || fix.timeNs <= 0L || fix.lat !in -90.0..90.0 ||
            fix.lon !in -180.0..180.0 || fix.accuracyM !in 0.1..MAX_FIX_ACCURACY_M
        ) {
            if (fix.accuracyM > MAX_FIX_ACCURACY_M && fix.timeNs > lastWeakFixTime) lastWeakFixTime = fix.timeNs
            rejected++
            return
        }
        val anchor = origin ?: EnuOrigin(fix.lat, fix.lon)
        val point = EnuProjection.toEnu(anchor, fix.lat, fix.lon, accuracyM = fix.accuracyM, utcMillis = fix.utcMillis)
        val previousGnss = lastGnssPoint
        if (previousFix != null && previousGnss != null) {
            val seconds = (fix.timeNs - previousFix.timeNs) / 1e9
            val jump = EnuProjection.distanceM(point, previousGnss)
            // Pedestrian speed plus the two fixes' uncertainty budget.
            if (seconds <= 0 || jump > 4.0 * seconds + 2 * hypot(fix.accuracyM, previousFix.accuracyM)) {
                rejected++
                return
            }
        }

        // Rotate the original initial-heading coordinates into ENU at the measurement
        // time, preserving any steps which arrived before a delayed first fix.
        if (previousFix == null && unanchored.isNotEmpty()) {
            val index = localTimes.indexOfLast { it <= fix.timeNs }
            if (index < 0) { rejected++; return }
            val theta = (localHeading ?: 0.0) +
                (fix.magneticDeclinationRad?.takeIf { it.isFinite() } ?: 0.0)
            val base = unanchored[index]
            val aligned = unanchored.map {
                val x = it.eastM-base.eastM
                val y = it.northM-base.northM
                it.copy(eastM=x*cos(theta)+y*sin(theta), northM=y*cos(theta)-x*sin(theta),
                    source="pdr_aligned")
            }
            prefix = aligned.take(index)
            if (index < aligned.lastIndex) {
                val zero = point.copy(accuracyM=null, source="anchor")
                append(track,zero)
                rememberPosition(fix.timeNs,zero)
                for (i in index+1..aligned.lastIndex) {
                    append(track,aligned[i])
                    rememberPosition(localTimes[i],aligned[i])
                }
                origin = anchor
                magneticDeclinationRad = theta-(localHeading ?: 0.0)
                lastFix = fix
                lastGnssPoint = point
                append(raw,point.copy(source="gnss"))
                return
            }
        }
        val predicted = track.lastOrNull()
        val atFix = if (fix.timeNs >= lastPositionTime) predicted
            else recentPositions.lastOrNull { it.first <= fix.timeNs }?.second
        if (predicted != null && atFix == null) {
            rejected++
            return
        }
        val reacquire = previousFix != null && fix.timeNs - previousFix.timeNs > REANCHOR_GAP_NS
        val corrected = if (predicted == null || atFix == null) {
            point.copy(accuracyM = null, source = "anchor")
        } else {
            // Apply the residual at the measurement's time, then preserve steps taken after it.
            val residual = EnuProjection.distanceM(point, atFix)
            val nominal = (8.0 / (8.0 + fix.accuracyM)).coerceIn(0.2, 0.65)
            val resuming = reacquire || recovering || weakAt(fix.timeNs) ||
                (previousFix != null && fix.timeNs-previousFix.timeNs > LIVE_FIX_NS)
            val gain = if (resuming) minOf(nominal, 1.5/residual.coerceAtLeast(.01)) else nominal
            recovering = resuming && residual*(1-gain) > 1.5
            EnuTrackPoint(
                predicted.eastM + gain * (point.eastM - atFix.eastM),
                predicted.northM + gain * (point.northM - atFix.northM),
                utcMillis = maxOf(fix.utcMillis, predicted.utcMillis),
                source = if (reacquire) "reanchor" else "corrected",
            )
        }
        origin = anchor
        fix.magneticDeclinationRad?.takeIf { it.isFinite() }?.let { magneticDeclinationRad = it }
        lastFix = fix
        lastGnssPoint = point
        lastPositionTime = maxOf(lastPositionTime, fix.timeNs)
        append(raw, point.copy(source = if (reacquire) "reanchor" else "gnss"))
        append(track, corrected)
        if (predicted != null && atFix != null) {
            val eastShift = corrected.eastM - predicted.eastM
            val northShift = corrected.northM - predicted.northM
            while (recentPositions.firstOrNull()?.first?.let { it <= fix.timeNs } == true) {
                recentPositions.removeFirst()
            }
            fun shifted(position: EnuTrackPoint) = position.copy(
                eastM = position.eastM + eastShift,
                northM = position.northM + northShift,
            )
            for (index in recentPositions.indices) {
                val (time, position) = recentPositions[index]
                recentPositions[index] = time to shifted(position)
            }
            recentPositions.addFirst(fix.timeNs to shifted(atFix))
        }
        rememberPosition(lastPositionTime, corrected)
    }

    fun snapshot(nowNs: Long): Snapshot {
        val fix = lastFix
        val noHeading = !headingValid || nowNs - headingTime > HEADING_MAX_AGE_NS
        val phase = when {
            mode == Mode.INDOOR -> if (noHeading) "等待航向" else "室内步行推算"
            (fix == null || nowNs - fix.timeNs > LIVE_FIX_NS || weakAt(nowNs)) && noHeading ->
                "GNSS 不可用，等待有效航向"
            fix == null -> "尚无可靠定位，正在记录相对轨迹"
            weakAt(nowNs) -> "GNSS 信号弱，步行推算中"
            nowNs - fix.timeNs > LIVE_FIX_NS -> "GNSS 中断，步行推算中"
            recovering -> "GNSS 恢复，渐进校正中"
            else -> "GNSS 校正中"
        }
        val anchored = track.toList()
        val local = unanchored.toList()
        val display = anchored.map { if (it.source=="reanchor") it.copy(source="gnss_resume") else it }
        val continuous = when {
            anchored.isEmpty() -> local
            prefix.isEmpty() || anchored.size >= CAPACITY -> display
            else -> prefix.takeLast(CAPACITY-anchored.size) + display
        }
        return Snapshot(anchored, raw.toList(), local, origin, steps, skipped, rejected, phase, continuous)
    }

    private fun weakAt(timeNs: Long): Boolean =
        lastWeakFixTime > (lastFix?.timeNs ?: 0L) && timeNs - lastWeakFixTime in 0L..LIVE_FIX_NS

    private fun rememberPosition(timeNs: Long, point: EnuTrackPoint) {
        if (recentPositions.size == 128) recentPositions.removeFirst()
        recentPositions.addLast(timeNs to point)
    }

    private fun append(points: ArrayDeque<EnuTrackPoint>, point: EnuTrackPoint) {
        if (points.size == CAPACITY) points.removeFirst()
        points.addLast(point)
    }

    companion object {
        const val CAPACITY = 4000
        private const val HEADING_MAX_AGE_NS = 500_000_000L
        private const val LIVE_FIX_NS = 3_000_000_000L
        private const val REANCHOR_GAP_NS = 20_000_000_000L
        const val MAX_FIX_ACCURACY_M = 20.0
    }
}
