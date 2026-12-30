# 标定数据格式契约 (CALIBRATION_FORMAT) — Phase 2 / v1

> 冻结文件：App 端（calibapp）与 PC 端（calibpc）都以此为准；修改需 Lead 同意并同步两端。
> 原则：**不伪造**任何内外参；每个数值必须来自真实/合成数据计算，并带 RMS 与样本数；
> 无法从公共 API 得到的量（相机↔GNSS 杆臂）显式标注 `unavailable` 并说明需物理测量。

## 1. 标定采集数据集（App 生成，PC 读取）

App 采集模式把数据写到 App 私有外部目录：
`<external-files-dir>/calibration/<datasetId>/`（无需存储权限，不上传）。

```text
<datasetId>/
  capture_manifest.json
  images/IMG_0001.png ...        # 全分辨率、无损 PNG（8-bit RGB）
  imu.csv                       # 采集期间连续 IMU（可选，若 IMU 不可用则无文件）
  gnss.csv                      # 采集期间定位点（可选）
```

### 1.1 capture_manifest.json

```json
{
  "schema": "sensorlab.calib_capture/v1",
  "dataset_id": "DS_20261201_173000",
  "created_utc_millis": 1764584400000,
  "created_utc_iso": "2026-12-01T09:00:00Z",
  "device": {"manufacturer": "ExampleVendor", "model": "DemoPhone", "android_sdk": 36},
  "board": {"cols": 9, "rows": 6, "square_size_mm": 25.0, "note": "内角点 9x6（棋盘格列/行内角点数）"},
  "camera_ids": ["0", "1"],
  "cameras": {
    "0": {"lens_facing": "back", "active_array": [4096, 3072], "sensor_orientation_deg": 90},
    "1": {"lens_facing": "front", "active_array": [2304, 1728], "sensor_orientation_deg": 270}
  },
  "pairing": {
    "mode": "single_camera",
    "note": "single_camera=单相机采集；simultaneous=多相机同一时刻采集同一棋盘；sequential_static=棋盘/设备静止下依次拍摄各相机",
    "pairs": []
  },
  "images": [
    {
      "index": 1,
      "file": "images/IMG_0001.png",
      "camera_id": "0",
      "pair_id": null,
      "width_px": 4096,
      "height_px": 3072,
      "sensor_timestamp_ns": 123456789012,
      "captured_elapsed_realtime_ns": 98765432100,
      "captured_utc_millis": 1764584400000,
      "exposure_ns": 8000000,
      "iso": 100,
      "focus_mode": "MANUAL",
      "focus_distance_diopters": 10.0,
      "zoom_ratio": 1.0,
      "imu_sample_index": 42,
      "note": ""
    }
  ],
  "imu": {"file": "imu.csv", "header": ["timestamp_ns", "gyro_x", "gyro_y", "gyro_z", "accel_x", "accel_y", "accel_z"]},
  "gnss": {"file": "gnss.csv", "has_fix": false},
  "notes": []
}
```

- `pairing.pairs`：当 `mode != single_camera` 时填写，例如
  `[{"id": 1, "images": {"0": "images/IMG_0001.png", "1": "images/IMG_0007.png"}}]`。
- `images[].file` 一律为相对数据集根目录的 POSIX 风格路径。
- 若某帧采集时手动参数不可用（设备无 MANUAL_SENSOR），对应字段写 null，不得伪造。

### 1.2 imu.csv

表头固定：`timestamp_ns,gyro_x,gyro_y,gyro_z,accel_x,accel_y,accel_z`

- `timestamp_ns`：`SensorEvent.timestamp` 原值（设备时钟域，CLOCK_BOOTTIME 语义），**不重写**；
- 角速度：rad/s，设备坐标系；
- 加速度：m/s²，设备坐标系，含重力；
- 行按时间升序；缺失文件/空文件表示该次采集没有 IMU 数据。

### 1.3 gnss.csv

表头固定：`utc_millis,lat_deg,lon_deg,alt_m,accuracy_m,speed_mps,bearing_deg`
（未知字段留空；无定位解时只有表头）。

## 2. calibration.json（PC 生成，App 导入展示 + AR 投影验证）

```json
{
  "schema": "sensorlab.calibration/v1",
  "generated_utc_millis": 1764585000000,
  "generated_utc_iso": "2026-12-01T09:10:00Z",
  "tool": "SensorLab PC Calibration v1 (numpy-only)",
  "source_dataset": "DS_20261201_173000",
  "device": {"manufacturer": "ExampleVendor", "model": "DemoPhone", "android_sdk": 36},
  "board": {"cols": 9, "rows": 6, "square_size_mm": 25.0},
  "intrinsics": {
    "0": {
      "width": 4096, "height": 3072,
      "fx": 3100.1, "fy": 3102.7, "cx": 2043.2, "cy": 1531.8, "skew": 0.0,
      "distortion_model": "brown_conrady",
      "k1": -0.09, "k2": 0.05, "p1": 0.0002, "p2": -0.0001, "k3": 0.0,
      "rms_reprojection_px": 0.21,
      "num_images": 12,
      "num_points": 648,
      "valid": true,
      "notes": []
    }
  },
  "extrinsics": {
    "inter_camera": [
      {"from": "0", "to": "1", "R": [1,0,0, 0,1,0, 0,0,1], "t_m": [0.05,0.0,0.0],
       "rms_px": 0.4, "method": "simultaneous_board", "valid": true, "notes": []}
    ],
    "imu_to_camera": [
      {"camera_id": "0", "R": [1,0,0, 0,1,0, 0,0,1], "t_m": [0,0,0],
       "rms_deg": 0.8, "method": "hand_eye_rotation_tsai_lenz", "translation_valid": false,
       "valid": true, "notes": ["仅旋转可解：IMU 无绝对姿态/位移参考"]}
    ]
  },
  "lever_arm": {
    "camera_to_gnss": {
      "status": "unavailable",
      "value_m": null,
      "reason": "Camera2/GNSS 公共 API 不暴露相机光心与 GNSS 天线相位中心之间的杆臂；需物理测量（钢尺/全站仪）后手工录入。"
    }
  },
  "images": [
    {"file": "images/IMG_0001.png", "camera_id": "0",
     "corners_2d": [[123.4, 456.7]],
     "board_R": [1,0,0, 0,1,0, 0,0,1], "board_t_m": [0.01, -0.02, 0.5],
     "rms_px": 0.19}
  ],
  "notes": []
}
```

约定：

- 矩阵 `R` 一律 **行主序 9 元素**（R[0..2] 为第一行）；`t_m` 单位米；
- 棋盘坐标系：棋盘平面 z=0，内角点 `(col*square, row*square)`（米，row/col 从 0 开始，
  顺序与 `corners_2d` 一致：按行优先）；
- `corners_2d` 为 PC 检测到的亚像素角点；App 用 `intrinsics`+`board_R`+`board_t_m` **独立复算**
  投影并给出 App 侧 RMS（AR 投影验证页），用于交叉验证，不直接信任 PC 的 `rms_px`；
- `invalid`/`valid=false` 的相机必须写明原因（如有效图像 <3、检测失败）；
- 任何字段无法计算时置 null 并在 `notes` 说明，禁止填占位数值。

## 3. PC 工具约定（tools/calib/）

- 纯 Python + numpy（不依赖 OpenCV；PNG 由自实现编解码器处理，必要时可用 Pillow，须在 README 说明）；
- 入口：`python tools/calib/pipeline.py --dataset <数据集目录> --out <calibration.json>`；
- 自检：`python tools/calib/selftest.py`（合成棋盘图 → 恢复已知内参/位姿，打印 PASS/FAIL 与误差）；
- 输出必须包含 `rms_reprojection_px`、`num_images`、`num_points`，以及每个失败图像的原因；
- 相机↔GNSS 杆臂：脚本只能输出 `unavailable` + 原因，不得用任何几何假设替代物理测量；
- 手眼：旋转可解；平移因 IMU 无绝对参考标注 `translation_valid=false`，并解释原因。

## 4. App 侧展示要求（calibapp）

1. 标定采集：可选相机、棋盘规格（内角点列/行、方格 mm）、全分辨率 PNG、锁定曝光/ISO/手动对焦、
   记录 IMU/GNSS 元数据；实时显示已采帧数与角度覆盖提示（不复用视觉跟踪，只做采集）。
2. calibration.json 导入（SAF）：显示内方位元素（fx,fy,cx,cy,畸变系数,RMS,样本数）与
   外方位元素（多摄相对 R/t、IMU-相机 R/t、杆臂状态）；无效字段明确标红/标注不可用。
3. AR 投影验证：在采集图像上叠加按导入参数重投影的棋盘网格/坐标轴，显示 App 复算 RMS，
   与 PC 报告对比；数据集缺失时给出手动选择图像的降级路径（或明确提示需原数据集）。
4. 杆臂（相机↔GNSS）：显示 `unavailable` + 需物理测量说明；若用户手工录入，标注 `USER_MEASURED`
   且不参与任何自动化计算。
