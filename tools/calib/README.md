# tools/calib — PC 侧标定流水线（纯 Python + numpy，无 OpenCV）

对应任务书 **F（标定）PC 侧**：读取 App 按 `CALIBRATION_FORMAT.md` 采集的数据集，
输出 App 可导入的 `sensorlab.calibration/v1` calibration.json。

- 依赖：仅 Python 3.8+ 与 numpy（本机实测 Python 3.12.14 + numpy 2.3.5）；
  **不依赖 OpenCV**；PNG 由自实现编解码器处理。
- 不联网、不新增第三方依赖、不做任何硬件假设。
- 无真机/无模拟器：本工具只做"离线计算"，所有真实数据验证需真机采集后在本机运行。

---

## 1. 用法

```powershell
# 标定（数据集目录需含 capture_manifest.json）
python tools/calib/pipeline.py --dataset <数据集目录> --out <输出 calibration.json>

# 可选：覆盖棋盘参数（列x行，或 列x行:方格mm）
python tools/calib/pipeline.py --dataset DS_x --out out/cal.json --board 9x6
python tools/calib/pipeline.py --dataset DS_x --out out/cal.json --board 9x6:25.0
python tools/calib/pipeline.py --dataset DS_x --out out/cal.json --square-mm 25.0
python tools/calib/pipeline.py --dataset DS_x --out out/cal.json --quiet --max-images 6

# 合成自检（约 1 分钟）：合成棋盘图 -> 全流水线 -> 恢复已知参数，打印 PASS/FAIL
python tools/calib/selftest.py
python tools/calib/selftest.py --work D:\tmp\calib_selftest --keep   # 保留合成数据集
```

退出码：`pipeline.py` 0=已输出 JSON（即使部分相机无效），2=数据集/manifest 无法读取；
`selftest.py` 0=全部 PASS，1=存在 FAIL。

---

## 2. 文件结构

| 文件 | 职责 |
|---|---|
| `pngio.py` | PNG 自实现编解码（numpy+zlib）。读：非隔行 8/16-bit 灰度/RGB/灰度A/RGBA，五种行过滤器（None/Sub/Up/Average/Paeth）向量化反过滤；写：8-bit 灰度/RGB/RGBA。可选 Pillow 兜底见 §7。 |
| `checkerboard.py` | 棋盘内角点检测：Harris 响应 + 5x5 NMS → 梯度边缘线交点亚像素 → 四象限"内角点/边界角点"判别 → 凸包四边形种子 + DLT 单应整数格点排序（迭代重拟合）→ **棋盘点对称性高精度亚像素细化**（见 §4）。失败帧返回中文原因，不抛异常。 |
| `zhang.py` | 张正友内参：归一化 DLT 单应 → Zhang 闭式 K → 单应分解位姿初值 → **分阶段联合 LM**（fx,fy,cx,cy → 再加 k1,k2,p1,p2 → 再加 k3，内参+全部位姿块状雅可比）→ RMS/样本数/每帧 R/t。含 Brown-Conrady 投影/反投影、Rodrigues、PnP（单帧位姿 LM）。 |
| `stereo.py` | 多摄相对外参（`simultaneous_board` / `sequential_static`）：每对图像 PnP → 相对位姿；对逐帧棋盘坐标系二面体对称枚举 4 种映射，用多对图像 RANSAC 一致性投票消歧 → R/t/RMS/method。 |
| `handeye.py` | IMU-相机手眼**旋转**（Tsai-Lenz 类四元数线性手眼）：陀螺积分相对旋转 + 棋盘位姿相对旋转 → 解 `R_A X = X R_B`；用旋转角不变性/残差搜索消解逐帧棋盘坐标系对称歧义；**平移不可观**，`translation_valid=false` 并说明原因。含 `imu.csv` 容错解析（见 §6）。 |
| `pipeline.py` | CLI：manifest 校验 → 逐图检测 → 各相机内参 → 多摄外参 → 手眼 → 杆臂 unavailable → 严格契约 JSON + 失败帧原因。 |
| `selftest.py` | 合成自检：PNG 往返/过滤器、检测负样本、注入角点验证 zhang/stereo、合成陀螺+翻转验证 handeye、渲染 PNG 数据集端到端跑 pipeline 并校验契约与精度、IMU 合并行语义、负样本。 |

---

## 3. 算法与坐标系约定

- **棋盘坐标系**：棋盘平面 `z=0`，内角点 `(col*square_m, row*square_m, 0)`，按行优先（与 `CALIBRATION_FORMAT.md` 一致）。
- **每帧 board_R/board_t_m**：棋盘→相机，`X_cam = R·X_board + t`；`R` 行主序 9 元素，`t` 米。
- **多摄相对外参**：`from -> to`，即 `X_to = R·X_from + t`（`R` 行主序 9 元素，`t` 米）；方法标注 `simultaneous_board` / `sequential_static`。
  - `simultaneous_board`：两相机同一时刻拍摄同一静止棋盘。
  - `sequential_static`：两相机依次拍摄，**要求两次拍摄之间棋盘与设备都不动**（如后置多摄共用视场、设备固定依次切换相机）；否则外参无意义，流水线会在 notes 中提示重新采集。
- **IMU-相机手眼**：输出 `R` 为 **imu→camera**（`p_cam = R·p_imu + t`），方法 `hand_eye_rotation_tsai_lenz`；`rms_deg` 为 `R_A·X = X·R_B` 的旋转角残差 RMS；`t_m = null` 且 `translation_valid=false`（陀螺无平移信息，加速度双重积分在标定时长内漂移不可用；相机-IMU 杆臂需物理测量）。
- **杆臂 camera_to_gnss**：恒为 `{"status":"unavailable","value_m":null,"reason":...}`，不做任何几何假设替代物理测量（契约要求）。
- **内参畸变模型**：Brown-Conrady，`distortion_model="brown_conrady"`，系数 `k1,k2,p1,p2,k3`；`skew` 固定 0（不估计，输出 0.0）。
- **RMS 定义**：`rms_reprojection_px = sqrt(mean_i((u_i-u_i^obs)^2 + (v_i-v_i^obs)^2))`，即 OpenCV 的 norm-based RMS；单帧 `images[].rms_px` 同定义。
- **像素坐标**：整数像素坐标为像素中心（OpenCV 约定），原点图像左上角，x 右 / y 下。

---

## 4. 精度（合成数据实测，2026-12-01，`selftest.py`）

| 项目 | 合成自检结果 |
|---|---|
| PNG 编解码 | 无损往返（最大差 0）；5 种过滤器全部正确 |
| 角点检测（合成 720x540、2x 超采样 + 噪声） | 12/12 帧成功，角点误差 ~0.01–0.1 px 量级（亚像素细化基于棋盘点对称性） |
| 内参（6 帧/相机，渲染 PNG 端到端） | fx/fy 相对误差 ~0.01–0.04%，主点 <0.3 px，RMS 0.03–0.05 px |
| 畸变 | k1 误差 ~0.002（真值 -0.16）；k3 在视角有限时弱约束（见 §7） |
| 内参（注入无噪角点） | fx/fy/cx/cy/畸变全部精确复现，RMS≈0 |
| 内参（注入 0.3 px 噪声） | fx 误差 0.073%，RMS 0.408 px |
| 多摄外参（注入角点+逐对随机坐标系对称） | R 误差 0.000°，t 误差 0.000 mm（合成），端到端渲染图 R≈0.02°，t≈0.6 mm，RMS≈0.05 px |
| IMU-相机手眼旋转（合成陀螺 200Hz + 3 帧坐标系翻转） | 旋转误差 ~0.13–0.15°，RMS ~0.03°（主要受陀螺梯形积分误差限制） |
| App 侧独立复算（JSON 参数重投影） | 最大 RMS 0.09 px |

> 以上全部为**合成数值验证**，不是真实设备精度。真实精度取决于镜头、曝光、棋盘平整度、
> 采集覆盖与 IMU 噪声；必须真机采集后复跑本工具并在报告/UI 中标注实测值。

---

## 5. 输入数据集（严格按 CALIBRATION_FORMAT.md §1）

```text
<datasetId>/
  capture_manifest.json   # schema=sensorlab.calib_capture/v1
  images/IMG_0001.png ... # 全分辨率无损 PNG（8-bit RGB），路径为 POSIX 相对路径
  imu.csv                 # 可选；表头固定，见 §6
  gnss.csv                # 可选；本工具仅在 manifest/notes 层面引用，不参与内参计算
```

- 每台相机至少 3 帧有效检测（推荐 ≥ 6 帧，尤其要估计畸变）；每帧必须检测到**完整** `cols × rows` 内角点，否则该帧记为失败并写明原因（不静默丢弃）。
- `pairing.pairs` 用于多摄外参：`[{"id":1,"images":{"0":"images/IMG_0001.png","1":"images/IMG_0007.png"}}]`；相机键为 manifest `camera_ids` 的字符串 id。
- 若 `pairing.mode="single_camera"` 或缺少 pairs，则 `extrinsics.inter_camera` 为空并在 notes 说明。

---

## 6. imu.csv 语义（App 采集约定，Lead 2026-12-01 确认）

App 写 `imu.csv` 的规则（写入 `capture_manifest.json` 的 notes）：

- 行时间戳 `timestamp_ns` = **陀螺事件时间**（有陀螺仪时）；加速度三列取该时刻之前
  **最近一次加速度计采样**（零阶保持），两传感器**不保证逐样本对齐**；
- 若设备无陀螺仪：按加速度事件写行、**陀螺三列留空**；
- 任意一组列可能为空字符串。

本工具解析策略（`handeye.load_imu_csv`）：

- 只取"陀螺三列完整"的行构造陀螺时间序列（时间戳即陀螺事件时间），
  缺陀螺的行计入 `rows_skipped`；加速度列不参与手眼旋转解算，允许缺失；
- 陀螺有效行 < 20 → `ok=false` 并给出中文原因（`extrinsics.imu_to_camera` 输出 `valid=false` + notes）；
- 行按时间戳排序、同时间戳去重；`selftest.py` 覆盖"部分行列留空"的解析；
- 输出 JSON 的顶层 notes 会记录该语义与实际使用行数。

---

## 7. 已知限制（诚实边界）

1. **真实图像未验证**：本机无真机、无模拟器，所有真实数据相关结论需真机采集后复跑。
   合成渲染图为理想纹理，真实照片的光照/运动模糊/反光/打印畸变可能降低检测成功率；
   失败帧会带原因输出，但成功率需真机验证。
2. **PNG 变体**：自实现仅支持 8/16-bit 非隔行灰度/RGB/RGBA；隔行、调色板、低位深 PNG
   会抛 `PngUnsupportedError`。若本机装有 Pillow（本机 bundled Python 自带），
   `read_png(..., allow_pillow=True)`（默认）会兜底；**算法不依赖 Pillow**。
   本机实测自实现解码与 Pillow 编码 PNG 交叉一致。
3. **畸变阶数**：Brown-Conrady 5 参数在视角覆盖不足时高度相关（尤其 k3），流水线
   在有效帧 < 6 时写入 notes 提示；建议采集 ≥ 8 帧、倾斜/远近/边角覆盖充分。
   流水线不做自动剔除误检帧的鲁棒核（仅对单帧 RMS 异常在后续版本考虑）。
4. **多摄**：需要两相机看到同一静止棋盘且图像对中有完整角点；`sequential_static`
   依赖"拍摄期间棋盘与设备静止"的物理假设，违反时外参无效（notes 提示）。
   当前不做时间同步校验（sensor_timestamp 差异），仅按 pairing.pairs 配对。
5. **手眼**：只解旋转（陀螺仪无平移参考）；依赖"标定期间棋盘世界参考静止"与
   "图像 sensor_timestamp_ns 与 imu.csv 同时间基准"两个假设；陀螺零偏未单独估计
   （短时标定影响小，长采集会累积），轴多样性不足时条件数提示。
   逐帧棋盘坐标系二面体对称（行/列翻转/180°）已用 IMU 一致性自动消歧；帧数 > 7 时
   用迭代搜索（非穷举），极端情况下可能选错，notes 会报告校正帧数。
6. **杆臂**：camera↔GNSS 杆臂一律 `unavailable`，需物理测量（钢尺/全站仪）后手工录入，
   PC 工具不提供任何替代估算。
7. **性能**：全分辨率 12MP PNG 单图检测约数秒（CPU 单线程 numpy）；12 帧数据集
   端到端约 1 分钟内。超大图像可预先降采样（会损失亚像素精度，当前未提供自动降采样）。
8. **检测器角度限制**：算法已知棋盘 `cols x rows`，若棋盘在图像中旋转接近 ±90°
   （长边接近竖直）仍可尝试排序，但极端透视/强畸变下可能失败并给出原因；
   真实采集建议棋盘长边大致水平/竖直，覆盖画面 30%–70%。

---

## 8. 输出 JSON 要点（sensorlab.calibration/v1）

严格遵循 `CALIBRATION_FORMAT.md` §2：

- `intrinsics.{camera_id}`：`width,height,fx,fy,cx,cy,skew,distortion_model,k1,k2,p1,p2,k3,rms_reprojection_px,num_images,num_points,valid,notes`；无效相机数值字段为 `null` 并写明原因。
- `extrinsics.inter_camera[]`：`from,to,R(行主序9),t_m,rms_px,method,valid,notes`（本实现额外输出 `num_pairs,symmetry`，便于审计）。
- `extrinsics.imu_to_camera[]`：`camera_id,R(行主序9),t_m(null),rms_deg,method,translation_valid,valid,notes`（额外 `num_pairs`）。
- `lever_arm.camera_to_gnss`：`status=unavailable,value_m=null,reason`。
- `images[]`：成功帧 `{file,camera_id,corners_2d,board_R,board_t_m,rms_px}`；
  失败帧 `{file,camera_id,valid:false,reason}`（契约要求失败原因）。
- 任何无法计算的量置 `null` 并在 `notes` 说明，禁止占位数值。

---

## 9. 自检覆盖（selftest.py，25 项）

1. 环境/numpy；
2. PNG 无损往返 + 5 种过滤器解码；
3. 纯色图检测失败原因；
4. zhang 注入角点（无噪）K/主点/畸变精确复现；
5. zhang 注入 0.3px 噪声 fx/fy 误差 < 0.5%；
6. stereo 注入角点 + 逐对随机棋盘对称 → R/t 复现；
7. 合成数据集落盘（13 张 PNG + manifest + imu.csv）；
8. handeye 合成陀螺 + 3 帧坐标系翻转 → imu→camera 旋转误差 < 1.5°；
9. imu.csv 合并行（陀螺空行/加速度空列）解析；
10. 缺列语义下仍可完成手眼；
11. 端到端 pipeline 渲染 PNG → calibration.json；
12. 契约顶层字段/board 字段；
13. 两相机内参精度（fx/fy<0.5%、主点<3px、k1<0.03、RMS<0.5px、样本数）；
14. 多摄外参精度（R<0.3°、t<3mm、RMS<0.5px、R 行主序正交）；
15. 手眼精度（<1.5°）+ translation_valid=false + t_m=null；
16. 杆臂 unavailable；
17. images[] 成功/失败帧字段与原因；
18. App 侧独立复算 RMS < 0.5px；
19. 负样本：zhang <3 帧、handeye 无 IMU、缺 manifest。

最近一次实跑结果见 `reports/phase2/05_calibration_pc.md`（PASS 25/25，约 57 s）。
