package com.sensorlab.android.gnss

import com.sensorlab.android.sensor.gnss.BasemapManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2 — [BasemapManifest] 纯 JVM 单测：basemap.json（sensorlab.basemap/v1）解析与异常路径。
 *
 * 覆盖 schema 校验、缺失字段、路径穿越、经纬度范围、扩展名、非法 JSON 等失败分支，
 * 并验证失败信息是用户可读的中文（不依赖 android.*，可直接在 JVM 运行）。
 */
class BasemapManifestTest {

    private val validJson = """{
        "schema": "sensorlab.basemap/v1",
        "label": "校园底图",
        "tiles": [
            {"file": "tile_0.png", "west": 116.30, "south": 39.95, "east": 116.31, "north": 39.96},
            {"file": "tile_1.png", "west": 116.31, "south": 39.95, "east": 116.32, "north": 39.96}
        ]
    }"""

    private fun parseOk(json: String): BasemapManifest.Result.Ok {
        val result = BasemapManifest.parse(json)
        assertTrue("期望解析成功，实际失败：" + describe(result), result is BasemapManifest.Result.Ok)
        return result as BasemapManifest.Result.Ok
    }

    private fun parseFailure(json: String): String {
        val result = BasemapManifest.parse(json)
        assertTrue("期望解析失败，实际成功", result is BasemapManifest.Result.Failure)
        return (result as BasemapManifest.Result.Failure).messageZh
    }

    private fun describe(result: BasemapManifest.Result): String = when (result) {
        is BasemapManifest.Result.Ok -> "Ok(label=" + result.label + ", tiles=" + result.tiles.size + ")"
        is BasemapManifest.Result.Failure -> "Failure(" + result.messageZh + ")"
    }

    @Test
    fun validManifestParsesLabelAndTiles() {
        val ok = parseOk(validJson)
        assertEquals("校园底图", ok.label)
        assertEquals(2, ok.tiles.size)
        val first = ok.tiles[0]
        assertEquals("tile_0.png", first.file)
        assertEquals(116.30, first.westLonDeg, 1e-12)
        assertEquals(39.95, first.southLatDeg, 1e-12)
        assertEquals(116.31, first.eastLonDeg, 1e-12)
        assertEquals(39.96, first.northLatDeg, 1e-12)
    }

    @Test
    fun blankLabelFallsBackToDefaultLabel() {
        val json = """{"schema":"sensorlab.basemap/v1","label":"   ","tiles":""" +
            """[{"file":"a.png","west":0,"south":0,"east":1,"north":1}]}"""
        assertEquals(BasemapManifest.DEFAULT_LABEL, parseOk(json).label)
    }

    @Test
    fun missingLabelAlsoFallsBackToDefault() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"a.png","west":0,"south":0,"east":1,"north":1}]}"""
        assertEquals(BasemapManifest.DEFAULT_LABEL, parseOk(json).label)
    }

    @Test
    fun wrongSchemaIsRejectedWithChineseReason() {
        val json = """{"schema":"sensorlab.basemap/v2","tiles":""" +
            """[{"file":"a.png","west":0,"south":0,"east":1,"north":1}]}"""
        val message = parseFailure(json)
        assertTrue(message.contains("schema"))
        assertTrue(message.contains("sensorlab.basemap/v1"))
    }

    @Test
    fun missingSchemaIsRejected() {
        val json = """{"label":"x","tiles":[{"file":"a.png","west":0,"south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains("schema"))
    }

    @Test
    fun malformedJsonIsRejected() {
        assertTrue(parseFailure("""{"schema": "sensorlab.basemap/v1", "tiles": [}""").contains("JSON"))
        assertTrue(parseFailure("").contains("空"))
        assertTrue(parseFailure("   ").contains("空"))
    }

    @Test
    fun nonObjectRootIsRejected() {
        assertTrue(parseFailure("""[{"file":"a.png"}]""").contains("顶层必须是 JSON 对象"))
    }

    @Test
    fun missingTilesArrayIsRejected() {
        assertTrue(parseFailure("""{"schema":"sensorlab.basemap/v1","label":"x"}""").contains("tiles"))
    }

    @Test
    fun emptyTilesArrayIsRejected() {
        assertTrue(parseFailure("""{"schema":"sensorlab.basemap/v1","tiles":[]}""").contains("为空"))
    }

    @Test
    fun tileMissingFileIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"west":0,"south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains("file"))
    }

    @Test
    fun tilePathTraversalIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"../evil.png","west":0,"south":0,"east":1,"north":1}]}"""
        val message = parseFailure(json)
        assertTrue(message.contains(".."))
    }

    @Test
    fun tileAbsolutePathIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"/sdcard/evil.png","west":0,"south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains("分隔符"))
    }

    @Test
    fun tileInSubdirectoryIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"tiles/tile_0.png","west":0,"south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains("分隔符"))
    }

    @Test
    fun nonPngTileIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"tile_0.jpg","west":0,"south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains(".png"))
    }

    @Test
    fun unsafeCharactersInFileNameAreRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"瓦片 0.png","west":0,"south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains("只允许"))
    }

    @Test
    fun reversedLongitudeRangeIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"a.png","west":116.32,"south":39.95,"east":116.31,"north":39.96}]}"""
        assertTrue(parseFailure(json).contains("经度范围无效"))
    }

    @Test
    fun reversedLatitudeRangeIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"a.png","west":116.30,"south":39.96,"east":116.31,"north":39.95}]}"""
        assertTrue(parseFailure(json).contains("纬度范围无效"))
    }

    @Test
    fun outOfRangeCoordinatesAreRejected() {
        val lonJson = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"a.png","west":200,"south":0,"east":201,"north":1}]}"""
        assertTrue(parseFailure(lonJson).contains("经度超出"))
        val latJson = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"a.png","west":0,"south":-95,"east":1,"north":-94}]}"""
        assertTrue(parseFailure(latJson).contains("纬度超出"))
    }

    @Test
    fun nonNumericCoordinateIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"a.png","west":"abc","south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains("west"))
    }

    @Test
    fun nullCoordinateIsRejected() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"a.png","west":null,"south":0,"east":1,"north":1}]}"""
        assertTrue(parseFailure(json).contains("west"))
    }

    @Test
    fun uppercasePngExtensionIsAccepted() {
        val json = """{"schema":"sensorlab.basemap/v1","tiles":""" +
            """[{"file":"TILE_0.PNG","west":0,"south":0,"east":1,"north":1}]}"""
        assertEquals("TILE_0.PNG", parseOk(json).tiles[0].file)
    }

    @Test
    fun validateFileNameReturnsNullForSafeName() {
        assertNull(BasemapManifest.validateFileName("tile_0.png"))
        assertNull(BasemapManifest.validateFileName("A-1.2.png"))
        assertNotNull(BasemapManifest.validateFileName(""))
        assertNotNull(BasemapManifest.validateFileName("a b.png"))
        assertNotNull(BasemapManifest.validateFileName("a.png.exe"))
    }

    @Test
    fun tooManyTilesAreRejected() {
        val builder = StringBuilder()
        builder.append("""{"schema":"sensorlab.basemap/v1","tiles":[""")
        val extra = BasemapManifest.MAX_TILES + 1
        for (index in 0 until extra) {
            if (index > 0) builder.append(',')
            builder.append("""{"file":"t_""")
            builder.append(index)
            builder.append(""".png","west":0,"south":0,"east":1,"north":1}""")
        }
        builder.append("]}")
        assertTrue(parseFailure(builder.toString()).contains("瓦片数量过多"))
    }

    @Test
    fun pngHeaderValidationWorks() {
        val signature = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        assertTrue(BasemapManifest.isPngHeader(signature))
        assertTrue(!BasemapManifest.isPngHeader(ByteArray(0)))
        assertTrue(!BasemapManifest.isPngHeader(byteArrayOf(0x50, 0x4E, 0x47)))
        assertTrue(!BasemapManifest.isPngHeader(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x00)))
        assertTrue(!BasemapManifest.isPngHeader("not a png at all".toByteArray()))
    }
}
