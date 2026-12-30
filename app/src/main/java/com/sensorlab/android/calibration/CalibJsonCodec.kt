package com.sensorlab.android.calibration

import com.sensorlab.android.core.util.JsonValue

/**
 * calibration.json 解析 + 严格校验（纯 Kotlin，无 android.* 依赖，可 JVM 单测）。
 *
 * 校验范围（与 CALIBRATION_FORMAT.md 第 2 节一致）：
 *  1. schema 必须为 [EXPECTED_SCHEMA]；
 *  2. 矩阵长度：R 必须为行主序 9 元素、t_m 必须为 3 元素；
 *  3. 数值有限性：所有参与计算的数值必须是有限值（NaN / Infinity / 1e999 一律拒绝）；
 *  4. valid 标志：每个相机内参 / 外参必须有布尔 valid；valid=true 的条目其数值字段必须齐全，
 *     valid=false 的条目允许 null，但空 notes 会给出警告（契约要求写明原因）。
 *
 * 解析失败返回 [Result.Failure]，errors 为**中文可读**的逐条错误；解析过程绝不抛出未捕获异常。
 * 校验成功但存在可疑之处（R 非正交、相机未出现在 intrinsics、角点数量不符等）写入 warnings，
 * UI 需红色/橙色标注，但不应阻止导入展示。
 */
object CalibJsonCodec {

    const val EXPECTED_SCHEMA: String = "sensorlab.calibration/v1"
    const val DISTORTION_MODEL: String = "brown_conrady"
    const val MAX_ERRORS = 40

    sealed class Result {
        data class Success(val calibration: CalibrationImport) : Result()

        data class Failure(val errors: List<String>) : Result() {
            /** 便于 UI 一次性展示。 */
            val summary: String get() = errors.joinToString("\n")
        }
    }

    /** 解析并严格校验 calibration.json 文本。 */
    fun parse(text: String): Result {
        val root = try {
            JsonValue.parse(text)
        } catch (t: Throwable) {
            val detail = t.message ?: t.javaClass.simpleName
            return Result.Failure(listOf("JSON 解析失败：$detail"))
        }
        val rootObj = root as? JsonValue.Obj
            ?: return Result.Failure(listOf("根节点必须是 JSON 对象，实际为 ${typeName(root)}"))
        return try {
            validate(rootObj.fields)
        } catch (t: Throwable) {
            Result.Failure(
                listOf(
                    "解析 calibration.json 时发生异常：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}",
                    "请确认文件来自 SensorLab PC Calibration 工具且未被手工破坏。",
                )
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 校验主体
    // ---------------------------------------------------------------------------------------------

    private fun validate(root: Map<String, JsonValue>): Result {
        val errors = ErrorSink()
        val warnings = ArrayList<String>()

        val schema = root.requiredString("", "schema", errors)
        if (schema != null && schema != EXPECTED_SCHEMA) {
            errors.add("schema 不匹配：期望 \"$EXPECTED_SCHEMA\"，实际 \"$schema\"。请使用本 App 支持的标定 JSON。")
        }
        val generatedMillis = root.optionalLong("", "generated_utc_millis", errors)
        val generatedIso = root.optionalString("", "generated_utc_iso", errors)
        val tool = root.optionalString("", "tool", errors)
        val sourceDataset = root.optionalString("", "source_dataset", errors)
        val device = parseDevice(root.optionalObject("", "device", errors), errors, warnings)
        val notes = root.stringList("", "notes", errors)

        val board = parseBoard(root.requiredObject("", "board", errors), errors)

        // ---- intrinsics ----
        val intrinsics = LinkedHashMap<String, CalibIntrinsics>()
        val intrinsicsObj = root.requiredObject("", "intrinsics", errors)
        if (intrinsicsObj != null) {
            if (intrinsicsObj.isEmpty()) errors.add("intrinsics 为空：至少需要一个相机的内参条目")
            for ((cameraId, value) in intrinsicsObj) {
                val path = "intrinsics[\"$cameraId\"]"
                val map = value as? JsonValue.Obj
                if (map == null) {
                    errors.add("$path 必须是 JSON 对象，实际为 ${typeName(value)}")
                    continue
                }
                val parsed = parseIntrinsics(cameraId, path, map.fields, errors, warnings)
                if (parsed != null) intrinsics[cameraId] = parsed
            }
        }

        // ---- extrinsics ----
        val interCamera = ArrayList<CalibExtrinsicInterCamera>()
        val imuToCamera = ArrayList<CalibExtrinsicImuCamera>()
        val extrinsicsObj = root.optionalObject("", "extrinsics", errors)
        if (extrinsicsObj != null) {
            val interArray = extrinsicsObj.optionalArray("extrinsics", "inter_camera", errors)
            if (interArray != null) {
                interArray.forEachIndexed { i, value ->
                    val path = "extrinsics.inter_camera[$i]"
                    val map = value as? JsonValue.Obj
                    if (map == null) {
                        errors.add("$path 必须是 JSON 对象，实际为 ${typeName(value)}")
                    } else {
                        parseInterCamera(path, map.fields, errors, warnings)?.let { interCamera.add(it) }
                    }
                }
            }
            val imuArray = extrinsicsObj.optionalArray("extrinsics", "imu_to_camera", errors)
            if (imuArray != null) {
                imuArray.forEachIndexed { i, value ->
                    val path = "extrinsics.imu_to_camera[$i]"
                    val map = value as? JsonValue.Obj
                    if (map == null) {
                        errors.add("$path 必须是 JSON 对象，实际为 ${typeName(value)}")
                    } else {
                        parseImuCamera(path, map.fields, errors, warnings)?.let { imuToCamera.add(it) }
                    }
                }
            }
        } else {
            warnings.add("未提供 extrinsics：多摄相对外参与 IMU-相机外参不可用。")
        }

        // ---- lever_arm ----
        val leverArmContainer = root.optionalObject("", "lever_arm", errors)
        val leverArm = parseLeverArm(
            leverArmContainer?.optionalObject("lever_arm", "camera_to_gnss", errors),
            errors,
            warnings,
        )

        // ---- images ----
        val images = ArrayList<CalibImageFrame>()
        val imagesArray = root.optionalArray("", "images", errors)
        if (imagesArray == null) {
            warnings.add("未提供 images 数组：AR 投影验证不可用（无法复算 corners_2d）。")
        } else {
            if (imagesArray.isEmpty()) warnings.add("images 数组为空：没有可用于 AR 投影验证的帧。")
            imagesArray.forEachIndexed { i, value ->
                val path = "images[$i]"
                val map = value as? JsonValue.Obj
                if (map == null) {
                    errors.add("$path 必须是 JSON 对象，实际为 ${typeName(value)}")
                } else {
                    parseImage(i + 1, path, map.fields, board, errors, warnings)?.let { images.add(it) }
                }
            }
        }

        // ---- 交叉校验（警告级） ----
        if (intrinsics.isNotEmpty()) {
            for ((cameraId, entry) in intrinsics) {
                if (!entry.valid) {
                    val reason = if (entry.notes.isEmpty()) "valid=false 但 notes 为空（契约要求写明原因）" else entry.notes.joinToString("；")
                    warnings.add("相机 $cameraId 的内参标记为无效：$reason")
                } else if (!entry.hasProjectionModel) {
                    warnings.add("相机 $cameraId 标记 valid=true，但内参/畸变系数不完整，无法做 AR 复算。")
                }
                if (images.isNotEmpty() && images.none { it.cameraId == cameraId }) {
                    warnings.add("相机 $cameraId 没有任何 images 帧，无法做 AR 投影验证。")
                }
            }
        }
        for (frame in images) {
            if (intrinsics[frame.cameraId] == null) {
                warnings.add("images 中的相机 \"${frame.cameraId}\" 未在 intrinsics 中定义（文件：${frame.file}）。")
            }
            if (frame.hasCorners && !frame.hasPose) {
                warnings.add("图像 ${frame.file} 有 corners_2d 但缺少 board_R/board_t_m，无法复算投影。")
            }
            if (!frame.hasCorners && frame.hasPose) {
                warnings.add("图像 ${frame.file} 有棋盘位姿但缺少 corners_2d，无法复算 RMS。")
            }
        }

        if (errors.hasAny()) return Result.Failure(errors.build())

        // board 解析失败时已产生错误，不会走到这里；为编译期确定性使用非空断言保护。
        val safeBoard = board ?: return Result.Failure(listOf("board 棋盘规格缺失或非法"))

        return Result.Success(
            CalibrationImport(
                schema = schema ?: EXPECTED_SCHEMA,
                generatedUtcMillis = generatedMillis,
                generatedUtcIso = generatedIso,
                tool = tool,
                sourceDataset = sourceDataset,
                device = device,
                board = safeBoard,
                intrinsics = intrinsics,
                interCamera = interCamera,
                imuToCamera = imuToCamera,
                leverArm = leverArm,
                images = images,
                notes = notes,
                warnings = warnings,
            )
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 子结构解析
    // ---------------------------------------------------------------------------------------------

    private fun parseDevice(
        map: Map<String, JsonValue>?,
        errors: ErrorSink,
        warnings: MutableList<String>,
    ): CalibDeviceInfo? {
        if (map == null) return null
        val manufacturer = map.optionalString("device", "manufacturer", errors) ?: ""
        val model = map.optionalString("device", "model", errors) ?: ""
        val androidSdk = map.optionalInt("device", "android_sdk", errors)
        if (manufacturer.isBlank() || model.isBlank()) {
            warnings.add("device 缺少 manufacturer/model：设备来源信息不完整。")
        }
        return CalibDeviceInfo(manufacturer = manufacturer, model = model, androidSdk = androidSdk)
    }

    private fun parseBoard(map: Map<String, JsonValue>?, errors: ErrorSink): CalibBoardSpec? {
        if (map == null) return null
        val cols = map.requiredInt("board", "cols", errors, min = 2)
        val rows = map.requiredInt("board", "rows", errors, min = 2)
        val squareMm = map.requiredDouble("board", "square_size_mm", errors, min = 0.0, exclusiveMin = true)
        if (cols == null || rows == null || squareMm == null) return null
        return CalibBoardSpec(cols = cols, rows = rows, squareSizeMm = squareMm)
    }

    private fun parseIntrinsics(
        cameraId: String,
        path: String,
        map: Map<String, JsonValue>,
        errors: ErrorSink,
        warnings: MutableList<String>,
    ): CalibIntrinsics? {
        val valid = map.requiredBoolean(path, "valid", errors) ?: false
        val width = if (valid) map.requiredInt(path, "width", errors, min = 1)
        else map.optionalInt(path, "width", errors)
        val height = if (valid) map.requiredInt(path, "height", errors, min = 1)
        else map.optionalInt(path, "height", errors)
        val fx = parseCameraValue(map, path, "fx", valid, errors)
        val fy = parseCameraValue(map, path, "fy", valid, errors)
        val cx = parseCameraValue(map, path, "cx", valid, errors)
        val cy = parseCameraValue(map, path, "cy", valid, errors)
        val skew = map.optionalDouble(path, "skew", errors)
        val rmsPx = if (valid) map.requiredDouble(path, "rms_reprojection_px", errors, min = 0.0)
        else map.optionalDouble(path, "rms_reprojection_px", errors)
        val numImages = if (valid) map.requiredInt(path, "num_images", errors, min = 1)
        else map.optionalInt(path, "num_images", errors)
        val numPoints = if (valid) map.requiredInt(path, "num_points", errors, min = 1)
        else map.optionalInt(path, "num_points", errors)

        if (fx != null && fx <= 0.0) errors.add("$path.fx 必须为正（实际 $fx）")
        if (fy != null && fy <= 0.0) errors.add("$path.fy 必须为正（实际 $fy）")

        val model = map.optionalString(path, "distortion_model", errors)
        if (model != null && !model.equals(DISTORTION_MODEL, ignoreCase = true)) {
            errors.add("$path.distortion_model 不支持：\"$model\"（当前仅支持 \"$DISTORTION_MODEL\"）")
        }
        // 畸变系数允许为 null（契约：无法计算时置 null 并在 notes 说明），但一旦出现必须是有限数值。
        val k1 = map.optionalDouble(path, "k1", errors)
        val k2 = map.optionalDouble(path, "k2", errors)
        val p1 = map.optionalDouble(path, "p1", errors)
        val p2 = map.optionalDouble(path, "p2", errors)
        val k3 = map.optionalDouble(path, "k3", errors)
        val distortion = if (model != null || k1 != null || k2 != null || p1 != null || p2 != null || k3 != null) {
            CalibDistortion(model = model ?: DISTORTION_MODEL, k1 = k1, k2 = k2, p1 = p1, p2 = p2, k3 = k3)
        } else {
            null
        }
        if (valid && distortion?.isComplete != true) {
            warnings.add("相机 $cameraId 的畸变系数不完整，AR 复算将不可用。")
        }
        return CalibIntrinsics(
            cameraId = cameraId,
            width = width,
            height = height,
            fx = fx,
            fy = fy,
            cx = cx,
            cy = cy,
            skew = skew,
            distortion = distortion,
            rmsReprojectionPx = rmsPx,
            numImages = numImages,
            numPoints = numPoints,
            valid = valid,
            notes = map.stringList(path, "notes", errors),
        )
    }

    private fun parseCameraValue(
        map: Map<String, JsonValue>,
        path: String,
        key: String,
        required: Boolean,
        errors: ErrorSink,
    ): Double? = if (required) map.requiredDouble(path, key, errors) else map.optionalDouble(path, key, errors)

    private fun parseInterCamera(
        path: String,
        map: Map<String, JsonValue>,
        errors: ErrorSink,
        warnings: MutableList<String>,
    ): CalibExtrinsicInterCamera? {
        val from = map.requiredString(path, "from", errors) ?: return null
        val to = map.requiredString(path, "to", errors) ?: return null
        val valid = map.requiredBoolean(path, "valid", errors) ?: false
        // 契约：valid=false 的外参允许 R/t_m 为 null（PC 端不写 0 占位）；valid=true 时必须给出。
        val r = if (valid) map.requiredMatrix3x3(path, "R", errors) else map.optionalMatrix3x3(path, "R", errors)
        val t = if (valid) map.requiredVector3(path, "t_m", errors) else map.optionalVector3(path, "t_m", errors)
        val rmsPx = if (valid) map.requiredDouble(path, "rms_px", errors, min = 0.0) else map.optionalDouble(path, "rms_px", errors)
        val method = map.optionalString(path, "method", errors)
        if (valid && method.isNullOrBlank()) {
            warnings.add("$path 标记 valid=true 但未提供 method，无法说明外参求解方法。")
        }
        if (r != null && !CalibMath.isRotationRowMajor(r)) {
            warnings.add("$path.R 不是正交旋转矩阵（RᵀR≠I 或 det≠1），请检查是否行/列主序写反或尺度错误。")
        }
        return CalibExtrinsicInterCamera(
            from = from,
            to = to,
            r = r ?: emptyList(),
            tMeters = t,
            rmsPx = rmsPx,
            method = method,
            valid = valid,
            notes = map.stringList(path, "notes", errors),
        )
    }

    private fun parseImuCamera(
        path: String,
        map: Map<String, JsonValue>,
        errors: ErrorSink,
        warnings: MutableList<String>,
    ): CalibExtrinsicImuCamera? {
        val cameraId = map.requiredString(path, "camera_id", errors) ?: return null
        val valid = map.requiredBoolean(path, "valid", errors) ?: false
        val r = if (valid) map.requiredMatrix3x3(path, "R", errors) else map.optionalMatrix3x3(path, "R", errors)
        val rmsDeg = if (valid) map.requiredDouble(path, "rms_deg", errors, min = 0.0)
        else map.optionalDouble(path, "rms_deg", errors)
        val method = map.optionalString(path, "method", errors)
        val translationValid = map.optionalBoolean(path, "translation_valid", errors) ?: run {
            if (valid) warnings.add("$path 缺少 translation_valid：按 false 处理（IMU 无绝对位移参考）。")
            false
        }
        // 契约：translation_valid=false 时 t_m 允许为 null（PC 端不写 0 占位）；true 时必须给出。
        val t = if (translationValid) map.requiredVector3(path, "t_m", errors)
        else map.optionalVector3(path, "t_m", errors)
        if (valid && method.isNullOrBlank()) {
            warnings.add("$path 标记 valid=true 但未提供 method，无法说明手眼求解方法。")
        }
        if (r != null && !CalibMath.isRotationRowMajor(r)) {
            warnings.add("$path.R 不是正交旋转矩阵（RᵀR≠I 或 det≠1），请检查是否行/列主序写反或尺度错误。")
        }
        return CalibExtrinsicImuCamera(
            cameraId = cameraId,
            r = r ?: emptyList(),
            tMeters = t,
            rmsDeg = rmsDeg,
            method = method,
            translationValid = translationValid,
            valid = valid,
            notes = map.stringList(path, "notes", errors),
        )
    }

    private fun parseLeverArm(
        map: Map<String, JsonValue>?,
        errors: ErrorSink,
        warnings: MutableList<String>,
    ): CalibLeverArm? {
        if (map == null) return null
        val status = map.requiredString("lever_arm.camera_to_gnss", "status", errors)
        val value = map.optionalVector3("lever_arm.camera_to_gnss", "value_m", errors)
        val reason = map.optionalString("lever_arm.camera_to_gnss", "reason", errors)
        val result = CalibLeverArm(status = status ?: "unknown", valueMeters = value, reason = reason)
        if (result.isUnavailable && reason.isNullOrBlank()) {
            warnings.add("lever_arm.status=unavailable 但未提供 reason：应说明“需物理测量”的原因。")
        }
        if (result.isUnavailable && value != null) {
            warnings.add("lever_arm.status=unavailable 却提供了 value_m：以 unavailable 为准，不采用该数值。")
        }
        if (!result.isUnavailable && value == null) {
            warnings.add("lever_arm.status=\"${status ?: "unknown"}\" 但未提供 value_m：杆臂数值不可用。")
        }
        return result
    }

    private fun parseImage(
        index: Int,
        path: String,
        map: Map<String, JsonValue>,
        board: CalibBoardSpec?,
        errors: ErrorSink,
        warnings: MutableList<String>,
    ): CalibImageFrame? {
        val fileRaw = map.requiredString(path, "file", errors) ?: return null
        val cameraId = map.requiredString(path, "camera_id", errors) ?: return null
        var file = fileRaw
        if (fileRaw.contains("\\")) {
            file = fileRaw.replace('\\', '/')
            warnings.add("$path.file 使用反斜杠路径，已归一化为 POSIX 风格（$file）。")
        }
        if (file.startsWith("/") || file.matches(Regex("^[A-Za-z]:.*"))) {
            errors.add("$path.file 必须是相对数据集根目录的路径，不允许绝对路径：\"$fileRaw\"")
        }
        if (file.split('/').any { it == ".." }) {
            errors.add("$path.file 不允许包含 '..'（禁止路径穿越）：\"$fileRaw\"")
        }
        val corners = parseCorners(path, map, errors)
        val boardR = map.optionalMatrix3x3(path, "board_R", errors)
        val boardT = map.optionalVector3(path, "board_t_m", errors)
        val rmsPx = map.optionalDouble(path, "rms_px", errors)
        if (boardR != null && !CalibMath.isRotationRowMajor(boardR)) {
            warnings.add("$path.board_R 不是正交旋转矩阵（RᵀR≠I 或 det≠1），请检查行主序约定。")
        }
        if (corners != null && board != null && corners.size != board.cornerCount) {
            warnings.add(
                "$path.corners_2d 数量 ${corners.size} 与棋盘内角点数 ${board.cornerCount}（${board.cols}×${board.rows}）不一致，该帧无法做逐点复算。"
            )
        }
        return CalibImageFrame(
            index = index,
            file = file,
            cameraId = cameraId,
            corners2d = corners,
            boardR = boardR,
            boardTMeters = boardT,
            rmsPx = rmsPx,
        )
    }

    private fun parseCorners(
        path: String,
        map: Map<String, JsonValue>,
        errors: ErrorSink,
    ): List<CalibPoint2>? {
        val value = map["corners_2d"] ?: return null
        if (value is JsonValue.Null) return null
        val array = value.asArrayOrNull()
        if (array == null) {
            errors.add("$path.corners_2d 必须是 [[u,v], ...] 数组，实际为 ${typeName(value)}")
            return null
        }
        val points = ArrayList<CalibPoint2>(array.size)
        for ((i, item) in array.withIndex()) {
            val pair = item.asArrayOrNull()
            if (pair == null || pair.size != 2) {
                errors.add("$path.corners_2d[$i] 必须是长度为 2 的 [u,v] 数组")
                continue
            }
            val u = pair[0].finiteNumberOrNull()
            val v = pair[1].finiteNumberOrNull()
            if (u == null || v == null) {
                errors.add("$path.corners_2d[$i] 含非有限数值或非数值")
                continue
            }
            points.add(CalibPoint2(u, v))
        }
        return if (points.isEmpty()) null else points
    }

    // ---------------------------------------------------------------------------------------------
    // JSON 字段读取辅助
    // ---------------------------------------------------------------------------------------------

    private fun typeName(value: JsonValue): String = when (value) {
        is JsonValue.Null -> "null"
        is JsonValue.Bool -> "boolean"
        is JsonValue.Num -> if (value.value.isFinite()) "number" else "非有限数值(\"${value.value}\"）"
        is JsonValue.Str -> "string"
        is JsonValue.Arr -> "array"
        is JsonValue.Obj -> "object"
    }

    private fun JsonValue.finiteNumberOrNull(): Double? {
        val number = this as? JsonValue.Num ?: return null
        return if (number.value.isFinite()) number.value else null
    }

    private fun fullPath(prefix: String, key: String): String = if (prefix.isEmpty()) key else "$prefix.$key"

    private fun Map<String, JsonValue>.requiredString(prefix: String, key: String, errors: ErrorSink): String? {
        val path = fullPath(prefix, key)
        val value = this[key]
        if (value == null || value is JsonValue.Null) {
            errors.add("$path 缺失（必须是字符串）")
            return null
        }
        if (value !is JsonValue.Str) {
            errors.add("$path 必须是字符串，实际为 ${typeName(value)}")
            return null
        }
        if (value.value.isBlank()) {
            errors.add("$path 不能为空字符串")
            return null
        }
        return value.value
    }

    private fun Map<String, JsonValue>.optionalString(prefix: String, key: String, errors: ErrorSink): String? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        if (value !is JsonValue.Str) {
            errors.add("$path 必须是字符串或 null，实际为 ${typeName(value)}")
            return null
        }
        return value.value
    }

    private fun Map<String, JsonValue>.requiredBoolean(prefix: String, key: String, errors: ErrorSink): Boolean? {
        val path = fullPath(prefix, key)
        val value = this[key]
        if (value == null) {
            errors.add("$path 缺失（必须是 true/false）")
            return null
        }
        if (value !is JsonValue.Bool) {
            if (value is JsonValue.Null) {
                errors.add("$path 为 null：valid 标志必须是明确的 true/false，不能缺失")
            } else {
                errors.add("$path 必须是 true/false，实际为 ${typeName(value)}")
            }
            return null
        }
        return value.value
    }

    private fun Map<String, JsonValue>.optionalBoolean(prefix: String, key: String, errors: ErrorSink): Boolean? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        if (value !is JsonValue.Bool) {
            errors.add("$path 必须是 true/false 或 null，实际为 ${typeName(value)}")
            return null
        }
        return value.value
    }

    private fun Map<String, JsonValue>.requiredDouble(
        prefix: String,
        key: String,
        errors: ErrorSink,
        min: Double? = null,
        exclusiveMin: Boolean = false,
    ): Double? {
        val path = fullPath(prefix, key)
        val value = this[key]
        if (value == null || value is JsonValue.Null) {
            errors.add("$path 缺失或为 null（必须是有限数值）")
            return null
        }
        val number = value as? JsonValue.Num
        if (number == null) {
            errors.add("$path 必须是数值，实际为 ${typeName(value)}")
            return null
        }
        if (!number.value.isFinite()) {
            errors.add("$path 必须是有限数值（NaN/Infinity 不允许）")
            return null
        }
        if (min != null) {
            if (exclusiveMin && number.value <= min) {
                errors.add("$path 必须大于 $min（实际 ${number.value}）")
                return null
            }
            if (!exclusiveMin && number.value < min) {
                errors.add("$path 必须 >= $min（实际 ${number.value}）")
                return null
            }
        }
        return number.value
    }

    private fun Map<String, JsonValue>.optionalDouble(prefix: String, key: String, errors: ErrorSink): Double? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        val number = value as? JsonValue.Num
        if (number == null) {
            errors.add("$path 必须是数值或 null，实际为 ${typeName(value)}")
            return null
        }
        if (!number.value.isFinite()) {
            errors.add("$path 必须是有限数值（NaN/Infinity 不允许）")
            return null
        }
        return number.value
    }

    private fun Map<String, JsonValue>.requiredInt(
        prefix: String,
        key: String,
        errors: ErrorSink,
        min: Int? = null,
    ): Int? {
        val path = fullPath(prefix, key)
        val value = this[key]
        if (value == null || value is JsonValue.Null) {
            errors.add("$path 缺失或为 null（必须是整数）")
            return null
        }
        val number = value as? JsonValue.Num
        if (number == null) {
            errors.add("$path 必须是整数，实际为 ${typeName(value)}")
            return null
        }
        val d = number.value
        if (!d.isFinite() || d != Math.floor(d) || d < Int.MIN_VALUE.toDouble() || d > Int.MAX_VALUE.toDouble()) {
            errors.add("$path 必须是整数（实际 ${number.value}）")
            return null
        }
        val intValue = d.toInt()
        if (min != null && intValue < min) {
            errors.add("$path 必须 >= $min（实际 $intValue）")
            return null
        }
        return intValue
    }

    private fun Map<String, JsonValue>.optionalInt(prefix: String, key: String, errors: ErrorSink): Int? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        val number = value as? JsonValue.Num
        if (number == null) {
            errors.add("$path 必须是整数或 null，实际为 ${typeName(value)}")
            return null
        }
        val d = number.value
        if (!d.isFinite() || d != Math.floor(d) || d < Int.MIN_VALUE.toDouble() || d > Int.MAX_VALUE.toDouble()) {
            errors.add("$path 必须是整数（实际 ${number.value}）")
            return null
        }
        return d.toInt()
    }

    private fun Map<String, JsonValue>.optionalLong(prefix: String, key: String, errors: ErrorSink): Long? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        val number = value as? JsonValue.Num
        if (number == null) {
            errors.add("$path 必须是整数或 null，实际为 ${typeName(value)}")
            return null
        }
        val d = number.value
        if (!d.isFinite() || d != Math.floor(d) || d < Long.MIN_VALUE.toDouble() || d > Long.MAX_VALUE.toDouble()) {
            errors.add("$path 必须是整数（实际 ${number.value}）")
            return null
        }
        return d.toLong()
    }

    private fun Map<String, JsonValue>.requiredObject(
        prefix: String,
        key: String,
        errors: ErrorSink,
    ): Map<String, JsonValue>? {
        val path = fullPath(prefix, key)
        val value = this[key]
        if (value == null || value is JsonValue.Null) {
            errors.add("$path 缺失或为 null（必须是 JSON 对象）")
            return null
        }
        val obj = value.asObjectOrNull()
        if (obj == null) {
            errors.add("$path 必须是 JSON 对象，实际为 ${typeName(value)}")
            return null
        }
        return obj
    }

    private fun Map<String, JsonValue>.optionalObject(
        prefix: String,
        key: String,
        errors: ErrorSink,
    ): Map<String, JsonValue>? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        val obj = value.asObjectOrNull()
        if (obj == null) {
            errors.add("$path 必须是 JSON 对象或 null，实际为 ${typeName(value)}")
            return null
        }
        return obj
    }

    private fun Map<String, JsonValue>.optionalArray(
        prefix: String,
        key: String,
        errors: ErrorSink,
    ): List<JsonValue>? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        val array = value.asArrayOrNull()
        if (array == null) {
            errors.add("$path 必须是数组或 null，实际为 ${typeName(value)}")
            return null
        }
        return array
    }

    private fun Map<String, JsonValue>.requiredMatrix3x3(
        prefix: String,
        key: String,
        errors: ErrorSink,
    ): List<Double>? = requiredDoubleArray(prefix, key, 9, errors)

    private fun Map<String, JsonValue>.optionalMatrix3x3(
        prefix: String,
        key: String,
        errors: ErrorSink,
    ): List<Double>? = optionalDoubleArray(prefix, key, 9, errors)

    private fun Map<String, JsonValue>.requiredVector3(
        prefix: String,
        key: String,
        errors: ErrorSink,
    ): List<Double>? = requiredDoubleArray(prefix, key, 3, errors)

    private fun Map<String, JsonValue>.optionalVector3(
        prefix: String,
        key: String,
        errors: ErrorSink,
    ): List<Double>? = optionalDoubleArray(prefix, key, 3, errors)

    private fun Map<String, JsonValue>.requiredDoubleArray(
        prefix: String,
        key: String,
        size: Int,
        errors: ErrorSink,
    ): List<Double>? {
        val path = fullPath(prefix, key)
        val value = this[key]
        if (value == null || value is JsonValue.Null) {
            errors.add("$path 缺失（必须是 $size 个有限数值的数组）")
            return null
        }
        return readDoubleArray(path, value, size, errors)
    }

    private fun Map<String, JsonValue>.optionalDoubleArray(
        prefix: String,
        key: String,
        size: Int,
        errors: ErrorSink,
    ): List<Double>? {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return null
        if (value is JsonValue.Null) return null
        return readDoubleArray(path, value, size, errors)
    }

    private fun readDoubleArray(path: String, value: JsonValue, size: Int, errors: ErrorSink): List<Double>? {
        val array = value.asArrayOrNull()
        if (array == null) {
            errors.add("$path 必须是数组，实际为 ${typeName(value)}")
            return null
        }
        if (array.size != size) {
            errors.add("$path 长度必须为 $size（实际 ${array.size} 个元素）")
            return null
        }
        val out = ArrayList<Double>(size)
        for ((i, item) in array.withIndex()) {
            val number = item as? JsonValue.Num
            if (number == null) {
                errors.add("$path[$i] 必须是数值，实际为 ${typeName(item)}")
                return null
            }
            if (!number.value.isFinite()) {
                errors.add("$path[$i] 必须是有限数值（NaN/Infinity 不允许）")
                return null
            }
            out.add(number.value)
        }
        return out
    }

    private fun Map<String, JsonValue>.stringList(prefix: String, key: String, errors: ErrorSink): List<String> {
        val path = fullPath(prefix, key)
        val value = this[key] ?: return emptyList()
        if (value is JsonValue.Null) return emptyList()
        val array = value.asArrayOrNull()
        if (array == null) {
            errors.add("$path 必须是字符串数组，实际为 ${typeName(value)}")
            return emptyList()
        }
        val out = ArrayList<String>(array.size)
        for ((i, item) in array.withIndex()) {
            if (item is JsonValue.Str) {
                out.add(item.value)
            } else if (item !is JsonValue.Null) {
                errors.add("$path[$i] 必须是字符串")
            }
        }
        return out
    }

    /** 汇总错误；超过 [MAX_ERRORS] 条时截断并注明总数，避免 UI 被大量错误刷屏。 */
    private class ErrorSink {
        private val messages = ArrayList<String>()
        private var total = 0

        fun add(message: String) {
            total += 1
            if (messages.size < MAX_ERRORS) messages.add(message)
        }

        fun hasAny(): Boolean = total > 0

        fun build(): List<String> {
            if (total <= MAX_ERRORS) return messages.toList()
            val shown = messages.toMutableList()
            shown.add("…错误过多：共 $total 条，仅显示前 $MAX_ERRORS 条")
            return shown
        }
    }
}
