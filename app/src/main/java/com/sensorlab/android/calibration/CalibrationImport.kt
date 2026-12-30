package com.sensorlab.android.calibration

/**
 * calibration.json 导入数据模型（纯 Kotlin，无 android.* 依赖，可 JVM 单测）。
 *
 * 字段与 CALIBRATION_FORMAT.md 第 2 节一一对应；本文件只描述"文件里写了什么"，
 * 解析与严格校验在 [CalibJsonCodec] 中完成。**本模型不伪造任何内外参**：
 * 可空字段表示 PC 端明确标注为无法计算（null），UI 必须显示"不可用"而不是填补默认值。
 */

/** 设备信息（calibration.json / capture_manifest.json 共用同一 schema 子结构）。 */
data class CalibDeviceInfo(
    val manufacturer: String,
    val model: String,
    val androidSdk: Int?,
) {
    val displayName: String
        get() = listOf(manufacturer, model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "未知设备" }
}

/** 棋盘规格：cols/rows 为**内角点**列/行数；square_size_mm 为方格物理边长（毫米）。 */
data class CalibBoardSpec(
    val cols: Int,
    val rows: Int,
    val squareSizeMm: Double,
) {
    val squareSizeM: Double get() = squareSizeMm / 1000.0
    val cornerCount: Int get() = cols * rows
    val displayText: String get() = "${cols}×${rows} 内角点 · ${squareSizeMm} mm"
}

/** Brown-Conrady 畸变系数；null 表示 PC 端未给出该系数（不得当作 0 展示）。 */
data class CalibDistortion(
    val model: String,
    val k1: Double?,
    val k2: Double?,
    val p1: Double?,
    val p2: Double?,
    val k3: Double?,
) {
    val isComplete: Boolean
        get() = model.equals("brown_conrady", ignoreCase = true) &&
            k1 != null && k2 != null && p1 != null && p2 != null && k3 != null

    fun toBrownConrady(): BrownConrady? {
        if (!isComplete) return null
        return BrownConrady(k1 = k1!!, k2 = k2!!, p1 = p1!!, p2 = p2!!, k3 = k3!!)
    }

    val displayText: String
        get() = if (!isComplete) "不可用（字段缺失）" else
            "k1=${fmt(k1)} k2=${fmt(k2)} p1=${fmt(p1)} p2=${fmt(p2)} k3=${fmt(k3)}"

    private fun fmt(value: Double?): String =
        if (value == null) "--" else String.format(java.util.Locale.ROOT, "%.6f", value)
}

/** 单相机内方位元素（intrinsics[camera_id]）。valid=false 时数值可为 null。 */
data class CalibIntrinsics(
    val cameraId: String,
    val width: Int?,
    val height: Int?,
    val fx: Double?,
    val fy: Double?,
    val cx: Double?,
    val cy: Double?,
    val skew: Double?,
    val distortion: CalibDistortion?,
    val rmsReprojectionPx: Double?,
    val numImages: Int?,
    val numPoints: Int?,
    val valid: Boolean,
    val notes: List<String> = emptyList(),
) {
    /** 是否具备完整可复算的针孔+畸变模型（缺任何一项都不能做 AR 重投影）。 */
    val hasProjectionModel: Boolean
        get() = valid && fx != null && fy != null && cx != null && cy != null && distortion?.isComplete == true

    /** 校验通过且数值完整时构造相机模型；否则返回 null（UI 显示原因，不做任何填补）。 */
    fun toPinholeCamera(): PinholeCamera? {
        if (!hasProjectionModel) return null
        val cameraFx = fx ?: return null
        val cameraFy = fy ?: return null
        val cameraCx = cx ?: return null
        val cameraCy = cy ?: return null
        val d = distortion?.toBrownConrady() ?: return null
        return PinholeCamera(
            fx = cameraFx,
            fy = cameraFy,
            cx = cameraCx,
            cy = cameraCy,
            skew = skew ?: 0.0,
            distortion = d,
        )
    }

    val dimensionsText: String
        get() = if (width != null && height != null) "${width}×${height}" else "未知分辨率"

    val distortionModelText: String get() = distortion?.model ?: "未提供"
}

/** 多摄相对外参（inter_camera[]）。from/to 为相机 ID，R 行主序 9 元素，t_m 米。 */
data class CalibExtrinsicInterCamera(
    val from: String,
    val to: String,
    val r: List<Double>,
    /** inter_camera 无效时允许为 null（不写 0 占位）。 */
    val tMeters: List<Double>?,
    val rmsPx: Double?,
    val method: String?,
    val valid: Boolean,
    val notes: List<String> = emptyList(),
)

/** IMU-相机外参（imu_to_camera[]）。translation_valid=false 表示平移不可解（IMU 无绝对参考）。 */
data class CalibExtrinsicImuCamera(
    val cameraId: String,
    val r: List<Double>,
    /** translation_valid=false 时为 null（IMU 无绝对位移参考，平移不可解）。 */
    val tMeters: List<Double>?,
    val rmsDeg: Double?,
    val method: String?,
    val translationValid: Boolean,
    val valid: Boolean,
    val notes: List<String> = emptyList(),
)

/**
 * 相机↔GNSS 杆臂。公共 API 无法得到，契约强制为 unavailable + 原因；
 * 用户如需使用只能在 App 内手工录入并标注 USER_MEASURED（不参与自动化计算）。
 */
data class CalibLeverArm(
    val status: String,
    val valueMeters: List<Double>?,
    val reason: String?,
) {
    val isUnavailable: Boolean
        get() = status.trim().equals("unavailable", ignoreCase = true)

    /** 仅当 status 不是 unavailable 且给了有限三元向量时为 true。 */
    val hasPhysicalValue: Boolean
        get() = !isUnavailable && valueMeters?.size == 3 && valueMeters.all { it.isFinite() }
}

/** calibration.json 中的单帧图像记录。corners_2d 与 board_R/board_t_m 缺一不可做 AR 验证。 */
data class CalibImageFrame(
    val index: Int,
    val file: String,
    val cameraId: String,
    val corners2d: List<CalibPoint2>?,
    val boardR: List<Double>?,
    val boardTMeters: List<Double>?,
    val rmsPx: Double?,
) {
    val hasCorners: Boolean get() = !corners2d.isNullOrEmpty()

    val hasPose: Boolean get() = boardR != null && boardTMeters != null

    /** 可做 App 侧独立复算的最小条件。 */
    val canReproject: Boolean get() = hasCorners && hasPose
}

/** calibration.json 导入结果根模型。 */
data class CalibrationImport(
    val schema: String,
    val generatedUtcMillis: Long?,
    val generatedUtcIso: String?,
    val tool: String?,
    val sourceDataset: String?,
    val device: CalibDeviceInfo?,
    val board: CalibBoardSpec,
    val intrinsics: Map<String, CalibIntrinsics>,
    val interCamera: List<CalibExtrinsicInterCamera>,
    val imuToCamera: List<CalibExtrinsicImuCamera>,
    val leverArm: CalibLeverArm?,
    val images: List<CalibImageFrame>,
    val notes: List<String>,
    val warnings: List<String> = emptyList(),
) {
    val cameraIds: List<String>
        get() = (intrinsics.keys + images.map { it.cameraId }).distinct()

    val validCameraIds: List<String>
        get() = intrinsics.values.filter { it.valid }.map { it.cameraId }

    /** 能做 App 侧复算的帧（有角点且有棋盘位姿）。 */
    val framesWithPose: List<CalibImageFrame>
        get() = images.filter { it.canReproject }

    fun intrinsicsOf(cameraId: String): CalibIntrinsics? = intrinsics[cameraId]

    fun framesOf(cameraId: String): List<CalibImageFrame> = images.filter { it.cameraId == cameraId }

    val imagesWithProjection: Int get() = framesWithPose.size
}
