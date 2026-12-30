package com.sensorlab.android.ui.trajectory

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import com.sensorlab.android.sensor.gnss.GeoPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.tan

private const val MIN_ZOOM = 3
private const val MAX_ZOOM = 18
private const val MAX_TILE_BYTES = 512 * 1024
private const val CACHE_AGE_MS = 7 * 24 * 60 * 60 * 1_000L

internal data class MapPoint(val x: Double, val y: Double) {
    operator fun plus(other: MapPoint) = MapPoint(x + other.x, y + other.y)
}

internal fun mercator(lat: Double, lon: Double): MapPoint {
    val phi = lat.coerceIn(-85.05112878, 85.05112878) * PI / 180
    return MapPoint(
        ((lon + 180) / 360).mod(1.0),
        (0.5 - asinh(tan(phi)) / (2 * PI)).coerceIn(0.0, 1.0),
    )
}

private fun GeoPoint.project() = mercator(latDeg, lonDeg)

internal fun wrappedDifference(x: Double, center: Double): Double =
    (x - center + 0.5).mod(1.0) - 0.5

private data class Tile(val x: Int, val y: Int, val zoom: Int) {
    val count get() = 1 shl zoom
    val canonical get() = copy(x = x.mod(count))
}

private data class TileState(val images: Map<Tile, ImageBitmap> = emptyMap(), val finished: Boolean = false)

private class TileCache(private val directory: java.io.File) {
    private val cache = LruCache<Tile, ImageBitmap>(64)

    fun prune() {
        directory.listFiles()?.filter { it.extension == "png" }
            ?.sortedByDescending { it.lastModified() }?.drop(256)?.forEach { it.delete() }
    }

    fun get(tile: Tile): ImageBitmap? {
        val key = tile.canonical
        cache.get(key)?.let { return it }
        val (x, y, z) = key
        val file = java.io.File(directory, "$z-$x-$y.png")
        val cached = if (file.length() in 1..MAX_TILE_BYTES.toLong()) {
            try { decode(file.readBytes()) } catch (_: IOException) { null }
        } else null
        if (cached != null && System.currentTimeMillis() - file.lastModified() < CACHE_AGE_MS) {
            cache.put(key, cached)
            return cached
        }
        val image = try {
            val url = URL("https://tile.openstreetmap.org/$z/$x/$y.png")
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 4_000
                connection.readTimeout = 4_000
                connection.setRequestProperty("User-Agent", "SensorLab-Android/1.0 (https://github.com/byhyl/android-sensor-lab-public)")
                if (connection.responseCode != 200) return cached
                val bytes = connection.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > MAX_TILE_BYTES) return cached
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                decode(bytes)?.also {
                    val atomic = android.util.AtomicFile(file)
                    try {
                        directory.mkdirs()
                        val stream = atomic.startWrite()
                        try {
                            stream.write(bytes)
                            atomic.finishWrite(stream)
                        } catch (error: IOException) {
                            atomic.failWrite(stream)
                        }
                    } catch (_: IOException) {
                        // The map can still display the tile if disk caching is unavailable.
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            null
        }
        image?.let { cache.put(key, it) }
        return image ?: cached
    }

    private fun decode(bytes: ByteArray): ImageBitmap? {
        val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, dimensions)
        if (dimensions.outWidth !in 1..512 || dimensions.outHeight !in 1..512) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }
}

@Composable
internal fun OnlineTrajectoryMap(
    origin: EnuOrigin,
    track: List<EnuTrackPoint>,
    reference: List<EnuTrackPoint>,
    localFallback: @Composable () -> Unit,
) {
    val directory = LocalContext.current.cacheDir
    val cache = remember(directory) { TileCache(java.io.File(directory, "osm-trajectory")) }
    val browser = LocalUriHandler.current
    val density = LocalDensity.current
    val tilePixels = with(density) { 256.dp.toPx() }
    val mapHeight = with(density) { 340.dp.roundToPx() }
    val trackGeo = remember(track, origin) { track.map { EnuProjection.toGeo(origin, it.eastM, it.northM, it.upM).project() } }
    val referenceGeo = remember(reference, origin) { reference.map { EnuProjection.toGeo(origin, it.eastM, it.northM, it.upM).project() } }
    val latest = trackGeo.lastOrNull() ?: mercator(origin.latDeg, origin.lonDeg)
    var zoom by remember(origin) { mutableIntStateOf(17) }
    var retry by remember { mutableIntStateOf(0) }
    var manuallyCentered by remember(origin) { mutableStateOf<MapPoint?>(null) }
    var width by remember { mutableIntStateOf(0) }
    val rawCenter = manuallyCentered ?: latest
    val center = MapPoint(rawCenter.x.mod(1.0), rawCenter.y.coerceIn(0.0, 1.0))
    val currentCenter by rememberUpdatedState(center)
    val count = 1 shl zoom
    val worldPixels = tilePixels.toDouble() * count
    val left = center.x * count - width / (2.0 * tilePixels)
    val top = center.y * count - mapHeight / (2.0 * tilePixels)
    val tiles = if (width == 0) emptyList() else buildList {
        val right = floor(left + width / tilePixels).toInt()
        val bottom = floor(top + mapHeight / tilePixels).toInt().coerceAtMost(count - 1)
        for (y in floor(top).toInt().coerceAtLeast(0)..bottom) {
            for (x in floor(left).toInt()..right) add(Tile(x, y, zoom))
        }
    }
    val result by produceState(TileState(), cache, tiles, retry) {
        value = TileState()
        if (tiles.isEmpty()) return@produceState
        delay(180)
        val images = withContext(Dispatchers.IO) {
            val slots = Semaphore(4)
            tiles.map { tile ->
                async {
                    slots.withPermit {
                        cache.get(tile)?.let { tile to it }
                    }
                }
            }.awaitAll().filterNotNull().toMap().also { cache.prune() }
        }
        value = TileState(images, finished = true)
    }
    val background = MaterialTheme.colorScheme.surfaceVariant
    val line = MaterialTheme.colorScheme.primary
    val referenceLine = MaterialTheme.colorScheme.tertiary
    Column {
        val failed = result.finished && result.images.isEmpty()
        val frame = Modifier.fillMaxWidth().height(340.dp).onSizeChanged { width = it.width }
        if (failed) {
            // Keep the width observer mounted while rendering the offline trajectory.
            androidx.compose.foundation.layout.Box(frame) { localFallback() }
        } else {
            Canvas(
                frame.clipToBounds().background(background).pointerInput(zoom, tilePixels) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        manuallyCentered = (manuallyCentered ?: currentCenter) + MapPoint(-drag.x / worldPixels, -drag.y / worldPixels)
                    }
                },
            ) {
                for (tile in tiles) {
                    val imagery = result.images[tile] ?: continue
                    val x0 = ((tile.x - left) * tilePixels).roundToInt()
                    val x1 = ((tile.x + 1 - left) * tilePixels).roundToInt()
                    val y0 = ((tile.y - top) * tilePixels).roundToInt()
                    val y1 = ((tile.y + 1 - top) * tilePixels).roundToInt()
                    val at = IntOffset(x0, y0)
                    val extent = IntSize(x1 - x0, y1 - y0)
                    drawImage(imagery, dstOffset = at, dstSize = extent)
                }
                fun screen(point: MapPoint) = Offset(
                    (size.width / 2 + wrappedDifference(point.x, center.x) * worldPixels).toFloat(),
                    (size.height / 2 + (point.y - center.y) * worldPixels).toFloat(),
                )
                val dash = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 5.dp.toPx()))
                referenceGeo.zipWithNext().forEach { (a, b) ->
                    drawLine(referenceLine, screen(a), screen(b), strokeWidth = 2.dp.toPx())
                }
                trackGeo.zipWithNext().forEachIndexed { i, (a, b) ->
                    val source = track[i + 1].source
                    if (source != "reanchor") drawLine(
                        line, screen(a), screen(b), strokeWidth = 3.dp.toPx(),
                        pathEffect = if (source == "pdr_bridge" || source == "pdr_aligned") dash else null,
                    )
                }
                trackGeo.lastOrNull()?.let { drawCircle(line, 5.dp.toPx(), screen(it)) }
            }
        }
        Text(
            when {
                failed -> "在线底图加载失败，正在显示本地轨迹。"
                !result.finished -> "正在加载在线底图…"
                result.finished && result.images.size < tiles.size -> "部分瓦片未加载"
                else -> "在线底图"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        TextButton(onClick = { browser.openUri("https://www.openstreetmap.org/copyright") }) {
            Text("© OpenStreetMap contributors")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            TextButton(onClick = { zoom-- }, enabled = zoom > MIN_ZOOM) { Text("缩小") }
            TextButton(onClick = { zoom++ }, enabled = zoom < MAX_ZOOM) { Text("放大") }
            TextButton(onClick = { manuallyCentered = null }) { Text("跟随轨迹") }
            if (failed || result.finished && result.images.size < tiles.size) {
                TextButton(onClick = { retry++ }) { Text("重试") }
            }
        }
    }
}
