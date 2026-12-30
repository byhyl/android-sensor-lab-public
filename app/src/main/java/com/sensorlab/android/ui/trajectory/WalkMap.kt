package com.sensorlab.android.ui.trajectory

import com.sensorlab.android.sensor.imu.Vec3
import kotlin.math.*

internal data class Pixel(val x: Double, val y: Double)

internal class Optics(val w: Int, val h: Int, val f: Double, val right: Vec3, val up: Vec3, val fy: Double = f, val cx: Double = w/2.0, val cy: Double = h/2.0) {
    val front = up.cross(right)
    fun ray(x: Int, y: Int) =
        (front * f + right * (x - cx) + up * ((cy - y)*f/fy)).normalized()

    fun project(v: Vec3): Pixel? {
        val z = front.dot(v)
        if (z < .05) return null
        return Pixel(cx + f * right.dot(v) / z, cy - fy * up.dot(v) / z)
    }

    fun predict(old: Optics, p: Corner): Corner? {
        val uv = project(old.ray(p.x, p.y)) ?: return null
        return Corner(uv.x.roundToInt(), uv.y.roundToInt())
    }
}

private const val HEIGHT = 1.4
private fun Vec3.floorHit() = if (z < -.31) this * (-HEIGHT / z) else null

// Least-squares closest approach of two unit viewing rays, in metres.
internal fun triangulate(origin: Vec3, a: Vec3, camera: Vec3, b: Vec3): Vec3? {
    val baseline = camera - origin
    val cos = a.dot(b)
    val det = 1 - cos * cos
    if (baseline.norm() < .15 || det < .0016 || cos < 0) return null
    val s = (baseline.dot(a) - cos * baseline.dot(b)) / det
    val t = s * cos - baseline.dot(b)
    if (s !in .3..10.0 || t !in .3..10.0) return null
    val p = origin + a * s
    val q = camera + b * t
    return if ((p - q).norm() < .018 * min(s, t)) (p + q) * .5 else null
}

internal fun consensus(votes: List<Vec3>, minimum: Int): Vec3? {
    if (votes.size < minimum) return null
    val group = votes.map { v -> votes.filter { (it - v).norm() < .08 } }.maxBy { it.size }
    if (group.size < minimum || group.size * 2 <= votes.size) return null
    return group.fold(Vec3.ZERO, Vec3::plus) * (1.0 / group.size)
}

internal data class Guidance(
    val label: String = "等待姿态",
    val cloud: List<Pixel> = emptyList(),
    val route: List<Pixel> = emptyList(),
    val size: Int = 0,
    val canReturn: Boolean = false,
    val warning: Boolean = false,
    val diagnostics: String = "",
    val depth: Double? = null,
    val hazards: List<Pixel> = emptyList(),
)

private data class Seed(val origin: Vec3, val ray: Vec3)
internal data class Mark(val bits: Long, val offset: Vec3)
internal data class Place(val location: Vec3, val direction: Vec3, val marks: List<Mark>, val travel: Double, val index: Int) {
    fun locate(current: List<Mark>): Vec3? {
        val used = mutableSetOf<Mark>()
        val votes = current.mapNotNull { m ->
            val best = marks.minBy { (it.bits xor m.bits).countOneBits() }
            val distance = (best.bits xor m.bits).countOneBits()
            if (distance > 10 || marks.any { it !== best &&
                    (it.bits xor m.bits).countOneBits() <= distance + 3 } || !used.add(best)) null
            else best.offset - m.offset
        }
        val shift = consensus(votes, 7) ?: return null
        return if (shift.norm() < .75) location + shift else null
    }
}

internal class WalkMap(saved: Scene? = null) {
    private val frozen = saved != null
    private var aligning = frozen
    private var yaw = 0.0
    private val history = ArrayDeque<Sample>()
    private val loops = ArrayDeque<Edge>()
    private var plan = emptyList<Int>()
    private var goal = -1
    private var cursor = 0
    @Synchronized fun snapshot() = Scene(path.toList(),places.toList(),history.toList(),loops.toList())
    @Synchronized fun restart() {
        aligning = places.isNotEmpty()
        lost = aligning
        last = null
        velocity = Vec3.ZERO
        cloud.clear()
        hits = 0
        plan = emptyList()
    }
    private val random = kotlin.random.Random(42)
    private val offsets = IntArray(256) { random.nextInt(-4, 5) }
    private var last: Optics? = null
    private var time = 0L
    private var position = Vec3.ZERO
    private var velocity = Vec3.ZERO
    private var landmarks = mapOf<Int, Vec3>()
    private var travel = 0.0
    private var seeds = mapOf<Int, Seed>()
    private val cloud = ArrayDeque<Pair<Long, Vec3>>()
    private val places = ArrayDeque<Place>()
    private val path = ArrayDeque<Vec3>()
    private var returning = false

    private var lost = false
    private var closures = 0
    private var lastCorrection = -10.0
    private var hits = 0

    init {
        if (saved != null) {
            path.addAll(saved.path)
            places.addAll(saved.keys)
            history.addAll(saved.points)
            loops.addAll(saved.loops)
            lost = true
        }
    }

    private fun closeLoop(place: Place, fix: Vec3) {
        val a = place.index
        val b = path.lastIndex
        if (b <= a+1 || (path[a]-fix).norm() > .8) return
        loops.add(Edge(a,b,fix-position+path[b]-path[a]))
        if (loops.size > 100) loops.removeFirst()
        val adjusted = optimize(path,loops)
        for (i in places.indices) {
            val k = places[i]
            places[i] = k.copy(location=k.location+(adjusted[k.index]-path[k.index]))
        }
        for (i in history.indices) {
            val p = history[i]
            history[i] = p.copy(point=p.point+(adjusted[p.node]-path[p.node]))
        }
        path.clear()
        path.addAll(adjusted)
    }

    private fun describe(gray: IntArray, w: Int, p: Corner): Long {
        fun sample(i: Int) = gray[(p.y + offsets[i]) * w + p.x + offsets[i + 1]]
        var bits = 0L
        for (i in offsets.indices step 4) {
            bits = (bits shl 1) or if (sample(i) < sample(i + 2)) 1L else 0L
        }
        return bits
    }

    @Synchronized fun frame(now: Long, raw: Optics?, points: List<Corner>, gray: IntArray, back: Boolean, step: ImuStep? = null, destination: Int = 0): Guidance {
        if (aligning && raw != null) {
            val current = points.mapNotNull { p ->
                val hit = raw.ray(p.x,p.y).floorHit() ?: return@mapNotNull null
                Mark(describe(gray,raw.w,p),hit)
            }
            var candidate: Vec3? = null
            var rotation = 0.0
            for (k in places) {
                if (abs(k.direction.z-raw.front.z)>.1 || abs(raw.front.z)>.96) continue
                val angle = atan2(k.direction.y,k.direction.x)-atan2(raw.front.y,raw.front.x)
                val fix = k.locate(current.map { it.copy(offset=it.offset.yaw(angle)) }) ?: continue
                if (candidate != null && ((fix-candidate).norm() > 1.0 || cos(rotation-angle)<.95))
                    return Guidance("场景重复 · 请换个角度重新定位")
                if (candidate == null) {
                    candidate = fix
                    rotation = angle
                }
            }
            if (candidate != null) {
                yaw = rotation
                aligning = false
            }
            if (aligning) return Guidance("等待重定位 · 对准建图时的地面")
        }
        val lens = raw?.let { Optics(it.w,it.h,it.f,it.right.yaw(yaw),it.up.yaw(yaw),it.fy,it.cx,it.cy) }
        val inertial = step?.let { ImuStep(it.displacement.yaw(yaw),it.velocity.yaw(yaw)) }
        val old = last
        last = lens
        val gap = now - time
        time = now
        if (lens == null) {
            lost = places.isNotEmpty()
            seeds = emptyMap()
            hits = 0
            return Guidance("缺少同步姿态")
        }
        val marks = points.mapNotNull { p ->
            val hit = lens.ray(p.x, p.y).floorHit() ?: return@mapNotNull null
            Mark(describe(gray, lens.w, p), hit)
        }
        val planar = if (old != null && gap in 1..400_000_000L) {
            consensus(points.mapNotNull { p ->
                if (!p.matched) return@mapNotNull null
                val a = old.ray(p.fromX, p.fromY).floorHit() ?: return@mapNotNull null
                val b = lens.ray(p.x, p.y).floorHit() ?: return@mapNotNull null
                a - b
            }, 5)?.takeIf { it.norm() < gap * 3e-9 + .04 }
        } else null
        val dt = gap*1e-9
        val fit = if (!lost && old != null && gap in 1..400_000_000L) {
            val prediction = if (inertial != null) velocity*dt + inertial.displacement else planar ?: velocity*dt
            val observations = points.mapNotNull { p ->
                if (!p.matched) return@mapNotNull null
                val world = landmarks[p.fromY*lens.w+p.fromX] ?: return@mapNotNull null
                (world-position) to lens.ray(p.x,p.y)
            }
            NativePose.estimate(observations,prediction,lens.f)?.takeIf {
                it.delta.norm() <= 3*dt+.04 && (it.delta-prediction).norm() < .25
            }
        } else null
        val delta = fit?.delta ?: planar
        if (places.isEmpty()) {
            if (marks.size < 9) return Guidance("请稍向下拍摄有纹理的地面")
            path.add(position)
        } else if (delta == null) lost = true
        else if (!lost && delta.norm() > .009) {
            position += delta
            travel += delta.norm()
        }
        velocity = if (delta == null || lost || delta.norm() <= .009) Vec3.ZERO
            else (velocity + (inertial?.velocity ?: Vec3.ZERO))*.3 + delta*(.7/dt)
        var event = ""
        if (lost || travel - lastCorrection > 2) {
            for (place in places) {
                if (place.direction.dot(lens.front) < .95 || (!lost && travel - place.travel < 4)) continue
                val fix = place.locate(marks) ?: continue
                if (!lost && (fix - position).norm() > 1.5) continue
                event = if (lost) "已重定位" else "回环 ${++closures}"
                if (!lost && !returning && !frozen) closeLoop(place,fix)
                if (lost) {
                    plan = emptyList()
                    if (!frozen && !back && (fix-position).norm()>1.0) {
                        while (path.lastIndex > place.index) path.removeLast()
                        places.removeAll { it.index > place.index }
                        history.removeAll { it.node > place.index }
                        loops.removeAll { it.b > place.index }
                    }
                }
                landmarks = emptyMap()
                velocity = Vec3.ZERO
                position = fix
                lastCorrection = travel
                lost = false
                seeds = emptyMap()
                cloud.clear()
                hits = 0
                break
            }
        }
        if (lost) {
            hits = 0
            return Guidance("定位丢失 · 对准先前拍过的地面")
        }
        if (!frozen && (!back || places.isEmpty()) && marks.size >= 9 && (places.isEmpty() || (position - places.last().location).norm() > .55 ||
                lens.front.dot(places.last().direction) < .92)) {
            places.add(Place(position, lens.front, marks, travel, path.lastIndex))
            if (places.size > 100) places.removeAt(1)
        }
        val nextLandmarks = mutableMapOf<Int, Vec3>()
        seeds = points.associate { p ->
            val ray = lens.ray(p.x, p.y)
            val seed = if (p.matched) seeds[p.fromY * lens.w + p.fromX] else null
            val point = seed?.let { triangulate(it.origin, it.ray, position, ray) }
            val previous = if (p.matched) landmarks[p.fromY*lens.w+p.fromX] else null
            val retained = previous?.takeIf { (it-position).normalized().dot(ray) > .9996 }
            (retained ?: point)?.let { nextLandmarks[p.y*lens.w+p.x] = it }
            if (point != null) {
                cloud.add(now to point)
                if (!frozen && !back) {
                    history.add(Sample(path.lastIndex,point))
                    if (history.size > 8000) history.removeFirst()
                }
                if (cloud.size > 600) cloud.removeFirst()
            }
            p.y * lens.w + p.x to if (seed == null || point != null ||
                (seed.origin - position).norm() > .8) Seed(position, ray) else seed
        }
        landmarks = nextLandmarks
        returning = back && path.size >= 4
        if (!returning) {
            plan = emptyList()
            if (!frozen && (path.last()-position).norm()>.45 && path.size<500) path.add(position)
        } else if (plan.isEmpty() || goal!=destination) {
            goal = destination.coerceIn(path.indices)
            val start = path.indices.minBy { (path[it]-position).norm() }
            plan = route(path,loops,start,goal)
            cursor = 0
        }
        val forward = lens.front.copy(z = 0.0).normalized()
        val side = forward.cross(Vec3.UP)
        val pixels = mutableListOf<Pixel>()
        val cells = mutableMapOf<Pair<Int, Int>,Pair<Pixel,Double>>()
        for ((seen, point) in cloud) {
            val v = point - position
            val uv = lens.project(v) ?: continue
            if (uv.x !in 0.0..lens.w.toDouble() || uv.y !in 0.0..lens.h.toDouble()) continue
            pixels.add(uv)
            if (now - seen in 0..500_000_000L && v.z in -1.1..0.35 && abs(v.dot(side)) < .45 && v.dot(forward) in .4..2.0)
                cells[uv.x.toInt()/10 to uv.y.toInt()/10] = uv to v.dot(forward)
        }
        // Require a coherent depth band; scattered returns at unrelated depths
        // should not combine into a single obstacle.
        val cluster = obstacleBand(cells.values.toList())
        hits = if (cluster.size >= 5) hits + 1 else 0
        val line = mutableListOf<Pixel>()
        var label = event.ifEmpty { "%s · %.1f m · 回环 %d".format(if (fit == null) "平面" else "三维",travel, closures) }
        if (returning) {
            while (cursor<plan.lastIndex && (path[plan[cursor]]-position).norm()<.65) cursor++
            val v = path[plan[cursor]] - position
            val arrived = cursor==plan.lastIndex && v.norm()<.65
            val angle = atan2(v.dot(side), v.dot(forward)) * 180 / PI
            label = when {
                v.norm()>1.8 -> "偏离路线 · 请回到已建路线"
                arrived -> if (goal==0) "接近起点" else "接近目的地"
                abs(angle) > 150 -> "请转身"
                angle > 25 -> "向右转"
                angle < -25 -> "向左转"
                else -> "沿路线前进"
            }
            if (!arrived && v.norm()<=1.8) for (i in plan.drop(cursor).take(10)) {
                line.add(lens.project(path[i] - position - Vec3.UP * HEIGHT) ?: break)
            }
        }
        return Guidance(label, pixels, line, history.size, path.size >= 4, hits >= 3,
            "XYZ %.2f  %.2f  %.2f m".format(position.x, position.y, position.z) +
                (fit?.let { " · ${it.count} 内点 · %.2f px".format(it.error) } ?: " · 平面估计"),
            if (hits>=3) cluster[cluster.size/2].second else null,
            if (hits>=3) cluster.map { it.first } else emptyList())
    }
}


internal fun obstacleBand(samples: List<Pair<Pixel,Double>>): List<Pair<Pixel,Double>> {
    val sorted = samples.sortedBy { it.second }
    var start = 0
    var best = 0
    var count = 0
    for (i in sorted.indices) {
        while (sorted[i].second-sorted[start].second > .4) start++
        if (i-start+1 > count) {
            best = start
            count = i-start+1
        }
    }
    return sorted.subList(best,best+count)
}
