package com.sensorlab.android.calibration

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * 无损 PNG 编码 + YUV_420_888 → RGB 转换单测。
 * 测试自己解析 PNG（签名、IHDR、分块 IDAT、每块 CRC32、解压后 filter=0 扫描行），
 * 不依赖任何图像库，因此可在 JVM 上验证编码器输出结构。
 */
class CalibImageTest {

    private fun planesPlanar(
        width: Int,
        height: Int,
        yValues: IntArray,
        uValues: IntArray,
        vValues: IntArray,
    ): Yuv420Planes = Yuv420Planes(
        width = width,
        height = height,
        y = ByteArray(yValues.size) { yValues[it].toByte() },
        u = ByteArray(uValues.size) { uValues[it].toByte() },
        v = ByteArray(vValues.size) { vValues[it].toByte() },
        yRowStride = width,
        yPixelStride = 1,
        uRowStride = (width + 1) / 2,
        uPixelStride = 1,
        vRowStride = (width + 1) / 2,
        vPixelStride = 1,
    )

    private fun grayPlanes(width: Int, height: Int, luma: Int): Yuv420Planes {
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        return planesPlanar(
            width = width,
            height = height,
            yValues = IntArray(width * height) { luma },
            uValues = IntArray(chromaWidth * chromaHeight) { 128 },
            vValues = IntArray(chromaWidth * chromaHeight) { 128 },
        )
    }

    // ---------------------------------------------------------------------------------------------
    // YUV → RGB
    // ---------------------------------------------------------------------------------------------

    @Test
    fun neutralChromaPreservesLumaAsGray() {
        val argb = CalibImage.yuvToArgb(grayPlanes(2, 2, 128))
        assertEquals(4, argb.size)
        for (pixel in argb) {
            assertEquals(0xFF808080.toInt(), pixel)
        }
    }

    @Test
    fun chromaChannelsFollowBt601() {
        val x = planesPlanar(
            width = 2,
            height = 2,
            yValues = intArrayOf(128, 128, 128, 128),
            uValues = intArrayOf(128),
            vValues = intArrayOf(200),
        )
        val pixel = CalibImage.yuvToArgb(x)[0]
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        assertEquals(229, r)
        assertEquals(77, g)
        assertEquals(128, b)
    }

    @Test
    fun channelsAreClampedToByteRange() {
        val planes = planesPlanar(
            width = 2,
            height = 2,
            yValues = intArrayOf(0, 0, 0, 0),
            uValues = intArrayOf(0),
            vValues = intArrayOf(0),
        )
        val pixel = CalibImage.yuvToArgb(planes)[0]
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        assertEquals(0, r)
        assertEquals(135, g)
        assertEquals(0, b)
    }

    @Test
    fun semiPlanarStridesMatchPlanarLayout() {
        // 4x2 图像：色度为半平面（U/V 各自 pixelStride=2、rowStride=4，模拟 NV12 交错布置）。
        val planar = planesPlanar(
            width = 4,
            height = 2,
            yValues = intArrayOf(10, 20, 30, 40, 50, 60, 70, 80),
            uValues = intArrayOf(90, 110),
            vValues = intArrayOf(120, 140),
        )
        val semiPlanar = Yuv420Planes(
            width = 4,
            height = 2,
            y = planar.y,
            u = byteArrayOf(90.toByte(), 0.toByte(), 110.toByte(), 0.toByte()),
            v = byteArrayOf(120.toByte(), 0.toByte(), 140.toByte(), 0.toByte()),
            yRowStride = 4,
            yPixelStride = 1,
            uRowStride = 4,
            uPixelStride = 2,
            vRowStride = 4,
            vPixelStride = 2,
        )
        assertArrayEquals(CalibImage.yuvToArgb(planar), CalibImage.yuvToArgb(semiPlanar))
        assertArrayEquals(CalibImage.yuvToRgb(planar), CalibImage.yuvToRgb(semiPlanar))
    }

    @Test(expected = IllegalArgumentException::class)
    fun insufficientPlaneDataIsRejected() {
        val planes = Yuv420Planes(
            width = 4,
            height = 4,
            y = ByteArray(3),
            u = ByteArray(4),
            v = ByteArray(4),
            yRowStride = 4,
            yPixelStride = 1,
            uRowStride = 2,
            uPixelStride = 1,
            vRowStride = 2,
            vPixelStride = 1,
        )
        CalibImage.yuvToArgb(planes)
    }

    // ---------------------------------------------------------------------------------------------
    // PNG 结构
    // ---------------------------------------------------------------------------------------------

    private class PngData(
        val width: Int,
        val height: Int,
        val bitDepth: Int,
        val colorType: Int,
        val raw: ByteArray,
        val idatChunks: Int,
    )

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun parsePng(bytes: ByteArray): PngData {
        val signature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        assertArrayEquals(signature, bytes.copyOfRange(0, 8))
        var position = 8
        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = 0
        var idatChunks = 0
        var sawEnd = false
        val idat = ByteArrayOutputStream()
        while (position + 12 <= bytes.size) {
            val length = readInt(bytes, position)
            assertTrue("PNG 块长度非法", length >= 0)
            val typeBytes = bytes.copyOfRange(position + 4, position + 8)
            val type = String(typeBytes, Charsets.US_ASCII)
            val dataStart = position + 8
            assertTrue("PNG 块越界", dataStart + length + 4 <= bytes.size)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(bytes, dataStart, length)
            assertEquals("PNG 块 CRC 不匹配: " + type, crc.value.toInt(), readInt(bytes, dataStart + length))
            when (type) {
                "IHDR" -> {
                    width = readInt(bytes, dataStart)
                    height = readInt(bytes, dataStart + 4)
                    bitDepth = bytes[dataStart + 8].toInt() and 0xFF
                    colorType = bytes[dataStart + 9].toInt() and 0xFF
                }
                "IDAT" -> {
                    idat.write(bytes, dataStart, length)
                    idatChunks += 1
                }
                "IEND" -> sawEnd = true
            }
            position = dataStart + length + 4
        }
        assertTrue("缺少 IEND 块", sawEnd)
        val inflater = Inflater()
        inflater.setInput(idat.toByteArray())
        val raw = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var guard = 0
        while (!inflater.finished() && guard++ < 100_000) {
            val produced = inflater.inflate(buffer)
            if (produced <= 0) break
            raw.write(buffer, 0, produced)
        }
        inflater.end()
        return PngData(width, height, bitDepth, colorType, raw.toByteArray(), idatChunks)
    }

    private fun rgbAt(png: PngData, x: Int, y: Int): Triple<Int, Int, Int> {
        val stride = 1 + png.width * 3
        val rowStart = y * stride
        assertEquals("扫描行 filter 必须为 0", 0, png.raw[rowStart].toInt())
        val offset = rowStart + 1 + x * 3
        return Triple(png.raw[offset].toInt() and 0xFF, png.raw[offset + 1].toInt() and 0xFF, png.raw[offset + 2].toInt() and 0xFF)
    }

    @Test
    fun writesRgbPngWithCorrectHeaderAndPixels() {
        val width = 3
        val height = 2
        val rgb = ByteArray(width * height * 3)
        for (index in rgb.indices) {
            rgb[index] = (index * 7 % 256).toByte()
        }
        val bytes = ByteArrayOutputStream().also { CalibImage.writeRgbPng(it, width, height, rgb) }.toByteArray()
        val png = parsePng(bytes)
        assertEquals(width, png.width)
        assertEquals(height, png.height)
        assertEquals(8, png.bitDepth)
        assertEquals(2, png.colorType)
        assertEquals(height * (1 + width * 3), png.raw.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val offset = (y * width + x) * 3
                val expected = Triple(rgb[offset].toInt() and 0xFF, rgb[offset + 1].toInt() and 0xFF, rgb[offset + 2].toInt() and 0xFF)
                assertEquals("像素 (" + x + "," + y + ")", expected, rgbAt(png, x, y))
            }
        }
    }

    @Test
    fun argbPngRoundTrip() {
        val width = 2
        val height = 2
        val argb = intArrayOf(
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFF123456.toInt(),
        )
        val bytes = ByteArrayOutputStream().also { CalibImage.writeArgbPng(it, width, height, argb) }.toByteArray()
        val png = parsePng(bytes)
        assertEquals(Triple(255, 0, 0), rgbAt(png, 0, 0))
        assertEquals(Triple(0, 255, 0), rgbAt(png, 1, 0))
        assertEquals(Triple(0, 0, 255), rgbAt(png, 0, 1))
        assertEquals(Triple(0x12, 0x34, 0x56), rgbAt(png, 1, 1))
    }

    @Test
    fun yuvToPngRoundTripMatchesRgbConversion() {
        val planes = planesPlanar(
            width = 3,
            height = 2,
            yValues = intArrayOf(10, 200, 60, 90, 30, 250),
            uValues = intArrayOf(100, 160),
            vValues = intArrayOf(200, 60),
        )
        val expected = CalibImage.yuvToRgb(planes)
        val bytes = ByteArrayOutputStream().also { CalibImage.writeYuv420Png(it, planes) }.toByteArray()
        val png = parsePng(bytes)
        assertEquals(3, png.width)
        assertEquals(2, png.height)
        for (y in 0 until 2) {
            for (x in 0 until 3) {
                val offset = (y * 3 + x) * 3
                val expectedRgb = Triple(
                    expected[offset].toInt() and 0xFF,
                    expected[offset + 1].toInt() and 0xFF,
                    expected[offset + 2].toInt() and 0xFF,
                )
                assertEquals(expectedRgb, rgbAt(png, x, y))
            }
        }
    }

    @Test
    fun largeIncompressibleImageUsesMultipleIdatChunks() {
        val width = 512
        val height = 128
        var seed = 12345L
        val argb = IntArray(width * height)
        for (index in argb.indices) {
            seed = (seed * 1103515245L + 12345L) and 0x7FFFFFFFL
            val r = ((seed ushr 16) and 0xFF).toInt()
            seed = (seed * 1103515245L + 12345L) and 0x7FFFFFFFL
            val g = ((seed ushr 16) and 0xFF).toInt()
            seed = (seed * 1103515245L + 12345L) and 0x7FFFFFFFL
            val b = ((seed ushr 16) and 0xFF).toInt()
            argb[index] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bytes = ByteArrayOutputStream().also { CalibImage.writeArgbPng(it, width, height, argb) }.toByteArray()
        val png = parsePng(bytes)
        assertEquals(width, png.width)
        assertEquals(height, png.height)
        assertTrue("IDAT 应分块写出，实际块数=" + png.idatChunks, png.idatChunks > 1)
        for (index in intArrayOf(0, 1, 255, 256, width * height - 1)) {
            val x = index % width
            val y = index / width
            val pixel = argb[index]
            assertEquals(
                Triple((pixel ushr 16) and 0xFF, (pixel ushr 8) and 0xFF, pixel and 0xFF),
                rgbAt(png, x, y),
            )
        }
    }

    @Test
    fun oneByOneImageEncodes() {
        val bytes = ByteArrayOutputStream().also { CalibImage.writeArgbPng(it, 1, 1, intArrayOf(0xFFABCDEF.toInt())) }.toByteArray()
        val png = parsePng(bytes)
        assertEquals(1, png.width)
        assertEquals(1, png.height)
        assertEquals(Triple(0xAB, 0xCD, 0xEF), rgbAt(png, 0, 0))
    }

    @Test
    fun dimensionsAreRequiredForPngWrite() {
        try {
            CalibImage.writeRgbPng(ByteArrayOutputStream(), 0, 1, ByteArray(0))
            throw AssertionError("宽高必须为正，应抛异常")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }
}
