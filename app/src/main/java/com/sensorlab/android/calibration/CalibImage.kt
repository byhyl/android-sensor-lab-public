package com.sensorlab.android.calibration

import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.roundToInt

/**
 * YUV_420_888 → RGB 与无损 PNG 编码（纯 JVM 逻辑，无 android.* 依赖，可 JVM 单测）。
 *
 * PNG 由自实现编码器写出：8-bit RGB（color type 2）、filter=None、zlib(Deflater)、
 * 分块 IDAT（每块 64 KiB），不依赖 android.graphics.Bitmap.compress，因此：
 *  - 编码过程可 JVM 单测（解压 IDAT 逐像素比对）；
 *  - 全分辨率 4096×3072 图像无需先分配 ARGB_8888 大图（逐行流式压缩）；
 *  - 输出为无损 8-bit RGB，不做任何 JPEG 量化。
 *
 * 色彩空间说明：Camera2 的 YUV_420_888 在多数设备为 full-range BT.601(JFIF) 编码，
 * 这里按 full-range 公式转换；若具体设备为 video-range，PNG 颜色会整体偏暗/偏亮，
 * 但棋盘角点检测基于灰度结构，不受影响。该限制写入报告。
 */
data class Yuv420Planes(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val yRowStride: Int,
    val yPixelStride: Int,
    val uRowStride: Int,
    val uPixelStride: Int,
    val vRowStride: Int,
    val vPixelStride: Int,
)

object CalibImage {

    private val PNG_SIGNATURE = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
    private const val IDAT_CHUNK_SIZE = 64 * 1024
    private const val PNG_COLOR_TYPE_RGB = 2
    private const val PNG_BIT_DEPTH = 8

    /** 兼容旧命名：YUV 平面 → ARGB int 数组（预览/测试用）。 */
    fun yuvToArgb(planes: Yuv420Planes): IntArray {
        validatePlanes(planes)
        val width = planes.width
        val height = planes.height
        val out = IntArray(width * height)
        var index = 0
        for (row in 0 until height) {
            val chromaRow = row / 2
            for (col in 0 until width) {
                val y = planes.y[row * planes.yRowStride + col * planes.yPixelStride].toInt() and 0xFF
                val u = planes.u[chromaRow * planes.uRowStride + (col / 2) * planes.uPixelStride].toInt() and 0xFF
                val v = planes.v[chromaRow * planes.vRowStride + (col / 2) * planes.vPixelStride].toInt() and 0xFF
                val r = clampChannel(y + 1.402 * (v - 128))
                val g = clampChannel(y - 0.344136 * (u - 128) - 0.714136 * (v - 128))
                val b = clampChannel(y + 1.772 * (u - 128))
                out[index++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /** YUV 平面 → 行优先 RGB 字节（每像素 3 字节），测试与预览复用。 */
    fun yuvToRgb(planes: Yuv420Planes): ByteArray {
        validatePlanes(planes)
        val width = planes.width
        val height = planes.height
        val out = ByteArray(width * height * 3)
        val rowBuffer = ByteArray(width * 3)
        for (row in 0 until height) {
            fillRgbRow(planes, row, rowBuffer)
            System.arraycopy(rowBuffer, 0, out, row * width * 3, rowBuffer.size)
        }
        return out
    }

    /** YUV_420_888 → 无损 PNG（8-bit RGB），直接写入 out。 */
    fun writeYuv420Png(out: OutputStream, planes: Yuv420Planes) {
        validatePlanes(planes)
        val encoder = PngEncoder(out, planes.width, planes.height)
        val rowBuffer = ByteArray(planes.width * 3)
        try {
            for (row in 0 until planes.height) {
                fillRgbRow(planes, row, rowBuffer)
                encoder.writeRgbRow(rowBuffer)
            }
            encoder.finish()
        } finally {
            encoder.close()
        }
    }

    /** 行优先 RGB 字节 → PNG（测试/小图用）。 */
    fun writeRgbPng(out: OutputStream, width: Int, height: Int, rgb: ByteArray) {
        require(width > 0 && height > 0) { "图像宽高必须为正" }
        require(rgb.size >= width * height * 3) { "RGB 数据不足：需要 ${width * height * 3} 字节，实际 ${rgb.size}" }
        val encoder = PngEncoder(out, width, height)
        try {
            for (row in 0 until height) {
                encoder.writeRgbRow(rgb, row * width * 3)
            }
            encoder.finish()
        } finally {
            encoder.close()
        }
    }

    /** ARGB int 数组 → PNG（测试/小图用）。 */
    fun writeArgbPng(out: OutputStream, width: Int, height: Int, argb: IntArray) {
        require(width > 0 && height > 0) { "图像宽高必须为正" }
        require(argb.size >= width * height) { "ARGB 数据不足：需要 ${width * height} 像素，实际 ${argb.size}" }
        val encoder = PngEncoder(out, width, height)
        val rowBuffer = ByteArray(width * 3)
        try {
            for (row in 0 until height) {
                var offset = 0
                val base = row * width
                for (col in 0 until width) {
                    val pixel = argb[base + col]
                    rowBuffer[offset++] = ((pixel ushr 16) and 0xFF).toByte()
                    rowBuffer[offset++] = ((pixel ushr 8) and 0xFF).toByte()
                    rowBuffer[offset++] = (pixel and 0xFF).toByte()
                }
                encoder.writeRgbRow(rowBuffer)
            }
            encoder.finish()
        } finally {
            encoder.close()
        }
    }

    /** PNG 文件尺寸上限保护：全分辨率图像也应远低于该值；超过说明数据异常。 */
    fun estimatePngUpperBoundBytes(width: Int, height: Int): Long = width.toLong() * height * 3L + 1024L

    private fun fillRgbRow(planes: Yuv420Planes, row: Int, rowBuffer: ByteArray) {
        val width = planes.width
        val chromaRow = row / 2
        var offset = 0
        for (col in 0 until width) {
            val y = planes.y[row * planes.yRowStride + col * planes.yPixelStride].toInt() and 0xFF
            val u = planes.u[chromaRow * planes.uRowStride + (col / 2) * planes.uPixelStride].toInt() and 0xFF
            val v = planes.v[chromaRow * planes.vRowStride + (col / 2) * planes.vPixelStride].toInt() and 0xFF
            rowBuffer[offset++] = clampChannel(y + 1.402 * (v - 128)).toByte()
            rowBuffer[offset++] = clampChannel(y - 0.344136 * (u - 128) - 0.714136 * (v - 128)).toByte()
            rowBuffer[offset++] = clampChannel(y + 1.772 * (u - 128)).toByte()
        }
    }

    private fun clampChannel(value: Double): Int = value.roundToInt().coerceIn(0, 255)

    private fun validatePlanes(planes: Yuv420Planes) {
        val width = planes.width
        val height = planes.height
        require(width > 0 && height > 0) { "图像宽高必须为正：${width}×${height}" }
        require(planes.yRowStride > 0 && planes.uRowStride > 0 && planes.vRowStride > 0) { "行跨距必须为正" }
        require(planes.yPixelStride > 0 && planes.uPixelStride > 0 && planes.vPixelStride > 0) { "像素跨距必须为正" }
        val yMax = (height - 1).toLong() * planes.yRowStride + (width - 1).toLong() * planes.yPixelStride
        require(yMax < planes.y.size) { "Y 平面数据不足：需要至少 ${yMax + 1} 字节，实际 ${planes.y.size}" }
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val uMax = (chromaHeight - 1).toLong() * planes.uRowStride + (chromaWidth - 1).toLong() * planes.uPixelStride
        val vMax = (chromaHeight - 1).toLong() * planes.vRowStride + (chromaWidth - 1).toLong() * planes.vPixelStride
        require(uMax < planes.u.size) { "U 平面数据不足：需要至少 ${uMax + 1} 字节，实际 ${planes.u.size}" }
        require(vMax < planes.v.size) { "V 平面数据不足：需要至少 ${vMax + 1} 字节，实际 ${planes.v.size}" }
    }

    /**
     * 流式 PNG 编码器：逐行写入（filter=None），IDAT 按 64 KiB 分块。
     * 只持有行缓冲与 IDAT 缓冲，内存占用与图像高度无关。
     */
    private class PngEncoder(
        private val out: OutputStream,
        private val width: Int,
        private val height: Int,
    ) {
        private val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        private val idatBuffer = ByteArray(IDAT_CHUNK_SIZE)
        private var idatLength = 0
        private val rowBuffer = ByteArray(1 + width * 3)
        private var rowsWritten = 0

        init {
            require(width > 0 && height > 0)
            out.write(PNG_SIGNATURE)
            writeChunk("IHDR", ihdrData())
        }

        fun writeRgbRow(rgb: ByteArray, offset: Int = 0) {
            require(rowsWritten < height) { "PNG 行数超出图像高度" }
            require(rgb.size - offset >= width * 3) { "RGB 行数据不足" }
            rowBuffer[0] = 0 // filter type 0 = None
            System.arraycopy(rgb, offset, rowBuffer, 1, width * 3)
            deflater.setInput(rowBuffer)
            var guard = 0
            while (!deflater.needsInput() && guard++ < 100_000) {
                val produced = deflater.deflate(idatBuffer, idatLength, idatBuffer.size - idatLength)
                if (produced <= 0) break
                idatLength += produced
                if (idatLength == idatBuffer.size) flushIdatChunk()
            }
            rowsWritten += 1
        }

        fun finish() {
            require(rowsWritten == height) { "PNG 行数不完整：应为 $height 行，实际 $rowsWritten 行" }
            deflater.finish()
            var guard = 0
            while (!deflater.finished() && guard++ < 100_000) {
                if (idatLength == idatBuffer.size) flushIdatChunk()
                val produced = deflater.deflate(idatBuffer, idatLength, idatBuffer.size - idatLength)
                if (produced > 0) {
                    idatLength += produced
                } else if (idatLength > 0) {
                    flushIdatChunk()
                } else {
                    break
                }
            }
            if (idatLength > 0) flushIdatChunk()
            writeChunk("IEND", ByteArray(0))
        }

        fun close() {
            try {
                deflater.end()
            } catch (t: Throwable) {
                // 已释放或从未使用时忽略：关闭阶段不掩盖原始异常。
            }
        }

        private fun ihdrData(): ByteArray {
            val data = ByteArray(13)
            putInt(data, 0, width)
            putInt(data, 4, height)
            data[8] = PNG_BIT_DEPTH.toByte()
            data[9] = PNG_COLOR_TYPE_RGB.toByte()
            data[10] = 0 // compression: deflate
            data[11] = 0 // filter method: adaptive (only type 0 used)
            data[12] = 0 // interlace: none
            return data
        }

        private fun flushIdatChunk() {
            if (idatLength <= 0) return
            writeChunk("IDAT", idatBuffer, idatLength)
            idatLength = 0
        }

        private fun writeChunk(type: String, data: ByteArray, dataLength: Int = data.size) {
            writeInt(dataLength)
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            out.write(typeBytes)
            if (dataLength > 0) out.write(data, 0, dataLength)
            val crc = CRC32()
            crc.update(typeBytes)
            if (dataLength > 0) crc.update(data, 0, dataLength)
            writeInt(crc.value.toInt())
        }

        private fun writeInt(value: Int) {
            out.write((value ushr 24) and 0xFF)
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        private fun putInt(target: ByteArray, offset: Int, value: Int) {
            target[offset] = ((value ushr 24) and 0xFF).toByte()
            target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
            target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
            target[offset + 3] = (value and 0xFF).toByte()
        }
    }
}
