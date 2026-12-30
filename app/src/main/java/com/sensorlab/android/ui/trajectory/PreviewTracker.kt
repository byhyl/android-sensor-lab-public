package com.sensorlab.android.ui.trajectory

import kotlin.math.sqrt

internal data class Corner(val x: Int, val y: Int, val fromX: Int = x, val fromY: Int = y, val matched: Boolean = false)

/** Small preview-only tracker. All coordinates are in the sampled texture, before screen rotation. */
internal class PreviewTracker(private val width: Int, private val height: Int) {
    private var previous: IntArray? = null
    private var corners = emptyList<Corner>()

    fun update(gray: IntArray, predict: (Corner) -> Corner? = { it }): List<Corner> {
        require(gray.size == width * height)
        val next = mutableListOf<Corner>()
        val last = previous
        if (last != null) {
            for (point in corners) {
                val match = matchPatch(last, gray, point, predict(point) ?: continue) ?: continue
                if (score(gray, match.x, match.y) > 1500 && separated(next, match.x, match.y)) {
                    next.add(match)
                }
            }
        }
        for (top in 4 until height - 4 step 21) {
            for (left in 4 until width - 4 step 21) {
                var best = 3000.0
                var candidate: Corner? = null
                for (y in top until minOf(top + 21, height - 4) step 2) {
                    for (x in left until minOf(left + 21, width - 4) step 2) {
                        val value = score(gray, x, y)
                        if (value > best && separated(next, x, y)) {
                            best = value
                            candidate = Corner(x, y)
                        }
                    }
                }
                candidate?.let(next::add)
                if (next.size >= 96) break
            }
            if (next.size >= 96) break
        }
        previous = gray
        corners = next
        return next
    }

    private fun separated(points: List<Corner>, x: Int, y: Int) = points.none {
        val dx = x - it.x
        val dy = y - it.y
        dx * dx + dy * dy < 144
    }

    private fun score(gray: IntArray, x: Int, y: Int): Double {
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (row in y - 1..y + 1) {
            for (i in row * width + x - 1..row * width + x + 1) {
                val dx = gray[i + 1] - gray[i - 1]
                val dy = gray[i + width] - gray[i - width]
                xx += dx * dx
                yy += dy * dy
                xy += dx * dy
            }
        }
        return (xx + yy - sqrt((xx - yy) * (xx - yy) + 4 * xy * xy)) / 2
    }

    private fun matchPatch(last: IntArray, gray: IntArray, point: Corner, center: Corner): Corner? {
        var best = 25 * 20
        var result: Corner? = null
        for (y in maxOf(4, center.y - 8)..minOf(height - 5, center.y + 8)) {
            for (x in maxOf(4, center.x - 8)..minOf(width - 5, center.x + 8)) {
                var error = 0
                for (dy in -2..2) {
                    val a = (point.y + dy) * width + point.x
                    val b = (y + dy) * width + x
                    for (dx in -2..2) error += kotlin.math.abs(last[a + dx] - gray[b + dx])
                    if (error >= best) break
                }
                if (error < best) {
                    best = error
                    result = Corner(x, y, point.x, point.y, true)
                }
            }
        }
        return result
    }
}
