package com.sensorlab.android.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * calibration.json 解析与严格校验单测：schema / 矩阵长度 / 数值有限性 / valid 标志 /
 * 中文错误信息 / 警告（非正交 R、未知相机、角点数量不符）等异常路径。
 */
class CalibJsonCodecTest {

    private val validIntrinsicsJson = """{"width":4096,"height":3072,"fx":3100.1,"fy":3102.7,"cx":2043.2,"cy":1531.8,"skew":0.0,"distortion_model":"brown_conrady","k1":-0.09,"k2":0.05,"p1":0.0002,"p2":-0.0001,"k3":0.0,"rms_reprojection_px":0.21,"num_images":12,"num_points":648,"valid":true,"notes":[]}"""

    private val validImageJson = """{"file":"images/IMG_0001.png","camera_id":"0","corners_2d":[[123.4,456.7],[124.0,458.0]],"board_R":[1,0,0,0,1,0,0,0,1],"board_t_m":[0.01,-0.02,0.5],"rms_px":0.19}"""

    private val validInterJson = """{"from":"0","to":"1","R":[1,0,0,0,1,0,0,0,1],"t_m":[0.05,0.0,0.0],"rms_px":0.4,"method":"simultaneous_board","valid":true,"notes":[]}"""

    private val validImuJson = """{"camera_id":"0","R":[1,0,0,0,1,0,0,0,1],"t_m":[0,0,0],"rms_deg":0.8,"method":"hand_eye_rotation_tsai_lenz","translation_valid":false,"valid":true,"notes":["仅旋转可解：IMU 无绝对姿态/位移参考"]}"""

    private val validLeverJson = """{"status":"unavailable","value_m":null,"reason":"Camera2/GNSS 公共 API 不暴露杆臂；需物理测量后手工录入。"}"""

    private fun baseJson(
        schema: String = "sensorlab.calibration/v1",
        intrinsics: String = validIntrinsicsJson,
        images: String = validImageJson,
        interCamera: String = validInterJson,
        imuCamera: String = validImuJson,
        leverArm: String = validLeverJson,
    ): String = """
{
  "schema": "$schema",
  "generated_utc_millis": 1764585000000,
  "generated_utc_iso": "2026-12-01T09:10:00Z",
  "tool": "SensorLab PC Calibration v1 (numpy-only)",
  "source_dataset": "DS_20261201_173000",
  "device": {"manufacturer": "ExampleVendor", "model": "DemoPhone", "android_sdk": 36},
  "board": {"cols": 9, "rows": 6, "square_size_mm": 25.0},
  "intrinsics": {"0": $intrinsics},
  "extrinsics": {
    "inter_camera": [$interCamera],
    "imu_to_camera": [$imuCamera]
  },
  "lever_arm": {"camera_to_gnss": $leverArm},
  "images": [$images],
  "notes": []
}
"""

    private fun json(
        schema: String = "sensorlab.calibration/v1",
        intrinsics: String = validIntrinsicsJson,
        images: String = validImageJson,
        interCamera: String = validInterJson,
        imuCamera: String = validImuJson,
        leverArm: String = validLeverJson,
    ): String = baseJson(schema, intrinsics, images, interCamera, imuCamera, leverArm)

    private fun successOf(text: String): CalibrationImport {
        val result = CalibJsonCodec.parse(text)
        assertTrue("期望解析成功，实际失败：" + (result as? CalibJsonCodec.Result.Failure)?.summary, result is CalibJsonCodec.Result.Success)
        return (result as CalibJsonCodec.Result.Success).calibration
    }

    private fun failureOf(text: String): CalibJsonCodec.Result.Failure {
        val result = CalibJsonCodec.parse(text)
        assertTrue("期望解析失败，实际成功", result is CalibJsonCodec.Result.Failure)
        return result as CalibJsonCodec.Result.Failure
    }

    private fun joinErrors(failure: CalibJsonCodec.Result.Failure): String = failure.errors.joinToString(" | ")

    // ---------------------------------------------------------------------------------------------
    // 正常路径
    // ---------------------------------------------------------------------------------------------

    @Test
    fun parsesContractSample() {
        val calibration = successOf(json())
        assertEquals("sensorlab.calibration/v1", calibration.schema)
        assertEquals(CalibJsonCodec.EXPECTED_SCHEMA, calibration.schema)
        assertEquals(1764585000000L, calibration.generatedUtcMillis)
        assertEquals("DS_20261201_173000", calibration.sourceDataset)
        assertEquals("ExampleVendor", calibration.device?.manufacturer)
        assertEquals(36, calibration.device?.androidSdk)
        assertEquals(9, calibration.board.cols)
        assertEquals(6, calibration.board.rows)
        assertEquals(25.0, calibration.board.squareSizeMm, 1e-12)
        assertEquals(54, calibration.board.cornerCount)
        assertEquals(3100.1, calibration.intrinsics["0"]?.fx ?: 0.0, 1e-9)
        assertTrue(calibration.intrinsics["0"]?.valid == true)
        assertTrue(calibration.intrinsics["0"]?.hasProjectionModel == true)
        assertNotNull(calibration.intrinsics["0"]?.toPinholeCamera())
        assertEquals(1, calibration.interCamera.size)
        assertEquals("0", calibration.interCamera[0].from)
        assertEquals(1, calibration.imuToCamera.size)
        assertFalse(calibration.imuToCamera[0].translationValid)
        assertEquals(1, calibration.images.size)
        assertEquals("images/IMG_0001.png", calibration.images[0].file)
        assertEquals(2, calibration.images[0].corners2d?.size)
        assertEquals(0.19, calibration.images[0].rmsPx ?: 0.0, 1e-12)
        assertTrue(calibration.images[0].canReproject)
        assertEquals(1, calibration.framesWithPose.size)
    }

    @Test
    fun unknownLeverArmIsUnavailableButParsed() {
        val calibration = successOf(json())
        val leverArm = calibration.leverArm
        assertNotNull(leverArm)
        assertTrue(leverArm!!.isUnavailable)
        assertNull(leverArm.valueMeters)
        assertFalse(leverArm.hasPhysicalValue)
        assertTrue(leverArm.reason!!.contains("物理测量"))
    }

    @Test
    fun cornersCountMismatchIsWarningNotFailure() {
        val calibration = successOf(json())
        assertTrue(
            "应有角点数量不一致警告",
            calibration.warnings.any { it.contains("corners_2d 数量") && it.contains("54") },
        )
    }

    @Test
    fun wrongSchemaIsRejected() {
        val failure = failureOf(json(schema = "sensorlab.calibration/v2"))
        assertTrue(joinErrors(failure).contains("schema 不匹配"))
        assertTrue(joinErrors(failure).contains("sensorlab.calibration/v1"))
    }

    @Test
    fun missingSchemaIsRejected() {
        val text = json().replace("\"schema\": \"sensorlab.calibration/v1\",", "")
        val failure = failureOf(text)
        assertTrue(joinErrors(failure).contains("schema 缺失"))
    }

    @Test
    fun malformedJsonIsRejectedWithReadableMessage() {
        val failure = failureOf("{ not json }")
        assertTrue(joinErrors(failure).contains("JSON 解析失败"))
    }

    @Test
    fun nonObjectRootIsRejected() {
        val failure = failureOf("[1, 2, 3]")
        assertTrue(joinErrors(failure).contains("根节点必须是 JSON 对象"))
    }

    @Test
    fun missingBoardIsRejected() {
        val text = json().replace("  \"board\": {\"cols\": 9, \"rows\": 6, \"square_size_mm\": 25.0},\n", "")
        val failure = failureOf(text)
        assertTrue(joinErrors(failure).contains("board 缺失"))
    }

    // ---------------------------------------------------------------------------------------------
    // 矩阵长度 / 数值有限性
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rotationMatrixWithWrongLengthIsRejected() {
        val broken = validImageJson.replace("\"board_R\":[1,0,0,0,1,0,0,0,1]", "\"board_R\":[1,0,0,0,1,0,0,1]")
        val failure = failureOf(json(images = broken))
        assertTrue(joinErrors(failure).contains("board_R"))
        assertTrue(joinErrors(failure).contains("长度必须为 9"))
    }

    @Test
    fun translationVectorWithWrongLengthIsRejected() {
        val broken = validImageJson.replace("\"board_t_m\":[0.01,-0.02,0.5]", "\"board_t_m\":[0.01,0.5]")
        val failure = failureOf(json(images = broken))
        assertTrue(joinErrors(failure).contains("board_t_m"))
        assertTrue(joinErrors(failure).contains("长度必须为 3"))
    }

    @Test
    fun nonFiniteNumberIsRejected() {
        val broken = validIntrinsicsJson.replace("\"fx\":3100.1", "\"fx\":1e999")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("fx"))
        assertTrue(joinErrors(failure).contains("有限"))
    }

    @Test
    fun nonNumericIntrinsicIsRejected() {
        val broken = validIntrinsicsJson.replace("\"fy\":3102.7", "\"fy\":\"3102.7\"")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("fy"))
        assertTrue(joinErrors(failure).contains("数值"))
    }

    @Test
    fun negativeFocalLengthIsRejected() {
        val broken = validIntrinsicsJson.replace("\"fx\":3100.1", "\"fx\":-1.0")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("必须为正"))
    }

    @Test
    fun validTrueRequiresIntrinsicNumbers() {
        val broken = validIntrinsicsJson.replace("\"fx\":3100.1", "\"fx\":null")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("fx"))
        assertTrue(joinErrors(failure).contains("缺失或为 null"))
    }

    @Test
    fun validTrueRequiresRms() {
        val broken = validIntrinsicsJson.replace("\"rms_reprojection_px\":0.21,", "")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("rms_reprojection_px"))
    }

    @Test
    fun validFalseCameraAllowsNullValues() {
        val minimal = """{"valid":false,"notes":["有效图像不足 3 张"]}"""
        val calibration = successOf(json(intrinsics = minimal))
        val entry = calibration.intrinsics["0"]
        assertNotNull(entry)
        assertFalse(entry!!.valid)
        assertFalse(entry.hasProjectionModel)
        assertNull(entry.toPinholeCamera())
        assertNull(entry.fx)
        assertTrue(calibration.warnings.any { it.contains("标记为无效") })
    }

    @Test
    fun validFalseWithoutNotesProducesWarning() {
        val minimal = """{"valid":false}"""
        val calibration = successOf(json(intrinsics = minimal))
        assertTrue(calibration.warnings.any { it.contains("valid=false 但 notes 为空") })
    }

    // ---------------------------------------------------------------------------------------------
    // valid 标志 / 畸变模型
    // ---------------------------------------------------------------------------------------------

    @Test
    fun missingValidFlagIsRejected() {
        val broken = validIntrinsicsJson.replace("\"valid\":true,", "")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("valid 缺失"))
    }

    @Test
    fun nullValidFlagIsRejected() {
        val broken = validIntrinsicsJson.replace("\"valid\":true,", "\"valid\":null,")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("valid"))
        assertTrue(joinErrors(failure).contains("null"))
    }

    @Test
    fun unsupportedDistortionModelIsRejected() {
        val broken = validIntrinsicsJson.replace("\"brown_conrady\"", "\"rational_polynomial\"")
        val failure = failureOf(json(intrinsics = broken))
        assertTrue(joinErrors(failure).contains("distortion_model 不支持"))
    }

    @Test
    fun validTrueCameraWithIncompleteDistortionWarns() {
        val broken = validIntrinsicsJson.replace("\"k3\":0.0,", "")
        val calibration = successOf(json(intrinsics = broken))
        assertTrue(calibration.warnings.any { it.contains("畸变系数不完整") })
        assertFalse(calibration.intrinsics["0"]!!.hasProjectionModel)
    }

    // ---------------------------------------------------------------------------------------------
    // 图像路径 / 角点
    // ---------------------------------------------------------------------------------------------

    @Test
    fun absoluteImagePathIsRejected() {
        val broken = validImageJson.replace("\"images/IMG_0001.png\"", "\"/sdcard/IMG_0001.png\"")
        val failure = failureOf(json(images = broken))
        assertTrue(joinErrors(failure).contains("相对数据集根目录"))
    }

    @Test
    fun pathTraversalIsRejected() {
        val broken = validImageJson.replace("\"images/IMG_0001.png\"", "\"../secret.png\"")
        val failure = failureOf(json(images = broken))
        assertTrue(joinErrors(failure).contains(".."))
    }

    @Test
    fun backslashPathIsNormalizedWithWarning() {
        val broken = validImageJson.replace("\"images/IMG_0001.png\"", "\"images\\\\IMG_0001.png\"")
        val calibration = successOf(json(images = broken))
        assertEquals("images/IMG_0001.png", calibration.images[0].file)
        assertTrue(calibration.warnings.any { it.contains("反斜杠") })
    }

    @Test
    fun invalidCornerPairIsRejected() {
        val broken = validImageJson.replace("[[123.4,456.7],[124.0,458.0]]", "[[123.4,456.7],[124.0]]")
        val failure = failureOf(json(images = broken))
        assertTrue(joinErrors(failure).contains("corners_2d"))
        assertTrue(joinErrors(failure).contains("长度为 2"))
    }

    @Test
    fun frameWithoutPoseWarns() {
        val broken = validImageJson.replace(",\"board_R\":[1,0,0,0,1,0,0,0,1],\"board_t_m\":[0.01,-0.02,0.5]", "")
        val calibration = successOf(json(images = broken))
        assertTrue(calibration.warnings.any { it.contains("缺少 board_R/board_t_m") })
        assertTrue(calibration.framesWithPose.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // 外参 / 警告
    // ---------------------------------------------------------------------------------------------

    @Test
    fun nonOrthonormalRotationProducesWarning() {
        val broken = validInterJson.replace("\"R\":[1,0,0,0,1,0,0,0,1]", "\"R\":[2,0,0,0,2,0,0,0,2]")
        val calibration = successOf(json(interCamera = broken))
        assertTrue(calibration.warnings.any { it.contains("不是正交旋转矩阵") })
        assertEquals(2.0, calibration.interCamera[0].r[0], 1e-12)
    }

    @Test
    fun imageCameraNotInIntrinsicsWarns() {
        val broken = validImageJson.replace("\"camera_id\":\"0\"", "\"camera_id\":\"9\"")
        val calibration = successOf(json(images = broken))
        assertTrue(calibration.warnings.any { it.contains("未在 intrinsics 中定义") })
    }

    @Test
    fun imuCameraMissingTranslationValidWarnsAndDefaultsFalse() {
        val broken = validImuJson.replace("\"translation_valid\":false,", "")
        val calibration = successOf(json(imuCamera = broken))
        assertFalse(calibration.imuToCamera[0].translationValid)
        assertTrue(calibration.warnings.any { it.contains("translation_valid") })
    }

    @Test
    fun leverArmUnavailableWithValueProducesWarning() {
        val broken = """{"status":"unavailable","value_m":[0.1,0.2,0.3],"reason":"需物理测量"}"""
        val calibration = successOf(json(leverArm = broken))
        assertTrue(calibration.leverArm!!.isUnavailable)
        assertFalse(calibration.leverArm!!.hasPhysicalValue)
        assertTrue(calibration.warnings.any { it.contains("以 unavailable 为准") })
    }

    @Test
    fun missingImagesIsWarningNotFailure() {
        val calibration = successOf(json(images = ""))
        assertTrue(calibration.images.isEmpty())
        assertTrue(calibration.warnings.any { it.contains("images") })
    }

    @Test
    fun errorMessagesAreChineseAndPointAtField() {
        val failure = failureOf("{ \"schema\": \"sensorlab.calibration/v1\" }")
        val text = joinErrors(failure)
        assertTrue(text.contains("board 缺失"))
        assertTrue(text.contains("intrinsics 缺失"))
        assertTrue(text.any { it.code in 0x4E00..0x9FFF })
    }

    @Test
    fun emptyObjectProducesMultipleFieldErrors() {
        val failure = failureOf("{}")
        assertTrue(failure.errors.isNotEmpty())
        assertTrue(failure.errors.size <= CalibJsonCodec.MAX_ERRORS + 1)
    }
}
