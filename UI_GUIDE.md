# UI 设计与交互指南 (UI_GUIDE)

> V1.0 UI/UX 已完成一次**设计系统级重建**：从"数据转储面板"升级为贴合科研仪器使用习惯的分层界面。
> 本文档定义视觉语言、组件库、导航结构、每屏信息架构与验收截图索引，后续新增页面必须遵循。

---

## 1. 设计目标

| 目标 | 落地方式 |
|---|---|
| **信息分层** | 每屏 = 1 个 Hero 状态卡（核心结论）→ 分区卡片（操作/数据）→ 折叠区（技术细节） |
| **高密度但不拥挤** | 4dp 网格、1dp 发丝描边替代阴影、等宽数字、紧凑指标块 |
| **实验状态一眼可见** | 顶部栏 Recording 胶囊（脉冲红点 + 时长 + 写入条数）、Hero 状态 pill |
| **数据可信感** | 真实数据用等宽字体；缺失一律 `--` 并说明原因；不使用假数据/占位数字 |
| **深浅色一致** | 语义色令牌（LabTone）而非硬编码色值；图表色板跨主题稳定 |
| **适配** | 手机竖屏底部导航、≥720dp 宽屏自动切换侧边导航栏；横竖屏/字体缩放均可用 |

## 2. 导航结构

```
底部导航（5 个主目的地）        右上「更多」菜单（4 个二级页面）
├── 总览 Overview              ├── 环境传感器 Environment
├── 惯性 IMU Lab               ├── 硬件审计 Hardware
├── 定位 GNSS Lab              ├── 历史数据 Sessions
├── 视觉 Vision Lab            └── 质量分析 Quality
└── 采集 Recording
```

- 顶部栏：品牌标记 + 当前页标题/副标题 + 记录状态胶囊 + 更多菜单；二级页面显示返回箭头。
- 系统返回键在二级页面返回主目的地，不退出 App。
- 深链（便于脚本/文档/快捷方式）：
  ```bat
  adb shell am start -n com.sensorlab.android/.ui.MainActivity --es screen IMU
  adb shell am start -n com.sensorlab.android/.ui.MainActivity --es screen QUALITY
  ```
  支持名称：OVERVIEW / IMU / GNSS / VISION / RECORD / ENVIRONMENT / HARDWARE / SESSIONS / QUALITY。

## 3. 设计令牌

| 类别 | 令牌 | 说明 |
|---|---|---|
| 间距 | `Space.xxs(2) xs(4) s(8) sm(10) m(12) ml(14) l(16) xl(20) xxl(24) xxxl(32)` dp | 4dp 节奏 |
| 圆角 | `Radius.xs(6) s(10) m(14) l(18) xl(24) pill(999)` | 卡片 14dp、胶囊 999dp |
| 尺寸 | `Sizes.touch(44) iconS/M/L(16/20/24) hairline(1) chartHeight(150) navBar(78) railWidth(88) contentMaxWidth(1080)` | 触控目标 ≥44dp |
| 状态色 | `LabTone.Neutral/Ok/Warn/Bad/Info/Accent/Violet` → 由 `toneColor(tone)` 解析 | 所有状态必须用语义 tone |
| 图表色 | `LocalLabColors.current.chart`（mint/cyan/violet/amber/rose） | 跨主题稳定，禁止另造颜色 |
| 字体 | `LabType.monoLarge/monoBig/mono/monoSmall/monoMicro/monoLabel` | 所有数值/时间戳/ID 必须等宽 |
| 暗色底 | `#080C14` 背景 / `#0F1623` 卡片 / `#35E0A1` 主色 | 默认随系统 |
| 亮色底 | `#F2F5FA` 背景 / `#FFFFFF` 卡片 / `#00875A` 主色 | 深/浅色均通过真机截图验证 |

## 4. 组件库（`ui/components`）

| 组件 | 用途 | 关键约定 |
|---|---|---|
| `HeroCard` | 每屏唯一的状态/主指标卡 | 渐变底 + tone 描边；内含标题、状态 pill、指标块、主按钮 |
| `LabCard` | 基础卡片 | 1dp 发丝描边、14dp 圆角、可点击 |
| `SectionTitle` | 卡片外的分区标题 | 必须带副标题说明数据含义 |
| `ScreenIntro` | 页面级标题（二级页可选） | 外壳已提供标题栏，一般不重复使用 |
| `MetricTile` | 指标块 | 值 + 单位；长数值自动降字号不截断；`--` 表示无数据 |
| `KeyValueRow` | 键值明细 | 标签与值 0.9 : 1.5 分栏，值等宽右对齐 |
| `StatusPill / `ToneTag / `LiveDot` | 状态胶囊 / 小标签 / 呼吸点 | 颜色必须来自 LabTone；采集状态用 `pulsing` |
| `PillChip` | 通道/频率/时长等选择 | 选中 = 主色描边 + 12% 填充；禁用降透明度 |
| `SegmentedControl` | 屏内子视图切换 | 每屏 2–4 个分区，避免超长滚动 |
| `LabButton` | 主/次/幽灵/危险按钮 | 主操作每屏 ≤2 个；危险操作用 `Danger` |
| `IconButtonLab` | 图标按钮 | 必须提供 contentDescription（无障碍） |
| `LabSwitchRow` | 模态开关 | 带副标题解释后果 |
| `DataTable` | 等宽数据表 | 数字列右对齐；超过 maxRows 自动折叠 |
| `CollapsibleCard` | 技术细节收纳 | 低频信息默认折叠 |
| `InfoNote` | 提示条 | 每屏 ≤2 条；使用 tone 表达严重程度 |
| `EmptyState / `LoadingState / `ErrorState` | 空/加载/错误 | 禁止"待实现"占位 |
| `ProgressBar / `RadialGauge` | 进度/环形仪表 | 不伪造百分比，未知进度用循环提示 |
| `LabLineChart / `LabChartCard` | 波形（含坐标轴、网格、图例、统计） | min/max 保留降采样；UI 刷新率与采样率解耦 |
| `LabBarChart` | 柱状图（C/N0、证据分布） | 支持逐柱颜色与数值标签 |
| `Sparkline` | 迷你趋势线 | 仅用于指标块内 |
| `LabIcon`（`ui/icons`） | 30+ 手绘线框图标 | Canvas 绘制、无第三方图标依赖；`strokeWidth` 类型为 `Dp` |

## 5. 每屏信息架构

| 页面 | Hero 核心 | 子视图 | 折叠细节 |
|---|---|---|---|
| 总览 | 实验状态 + 传感器/相机/GNSS/存储 + 开始采集/最近数据 | —（单页滚动：快速实验 4 个预设卡、能力状态、最近会话、设备信息） | 设备信息 |
| 惯性 IMU | 运行状态 + 请求/声明/实测三档频率 + 开始/停止 | 实时 / 波形 / 姿态 / 通道详情 | 厂商私有传感器探测、坐标系说明 |
| 定位 GNSS | 定位状态 + LAT/LON/ELL + 精度/TTFF + 开始/停止/单次 | 定位 / 星座 / 原始观测 / 时间基准 | 能力审计、观测判据 |
| 视觉 Camera2 | 相机状态 + Cam ID/facing/level/时间戳来源/FPS + 打开/单帧 | 预览 / 能力 / 采集记录 | 技术细节与数据完整性 |
| 采集 Recording | 会话状态 + 写入/丢弃/队列/速率 + 开始/停止 | —（配置区：IMU 通道、采样率、环境、GNSS/相机、时长与存储） | 数据格式提示 |
| 环境 | 可用通道/连续型/事件型 + 开始 | 实时读数 / 采样配置 | 采样语义说明 |
| 硬件审计 | 证据链（枚举/收数据/仅注册/不可用）+ 审计耗时 + 全面审计/快速枚举/导出 | 概览 / 清单 / 相机 / 卫星 / 连接 / 权限 | PackageManager 特性、审计备注 |
| 历史数据 | 会话数/数据量/总行数 + 刷新 | —（筛选 chips + 会话卡：查看/导出/删除） | 文件结构、质量报告摘要 |
| 质量分析 | 会话 + 通道/样本/事件 + 运行分析/导出 | 总览 / 通道统计 / 定位与视觉 / 完整性 | 判定口径、事件码说明、报告原文 |

## 6. 交互模式

1. **一键实验**：总览的 4 个预设卡（静态 IMU 60s / 环境光 30s / 相机 10 帧 / 全模态 30s）点击即启动采集并跳转「采集」页；重复启动被拒绝并提示。
2. **采集流程**：Hero 常驻开始/停止；采集中配置区自动锁定置灰；顶部栏显示 REC 胶囊；停止后展示「会话已保存」卡片并可跳转历史数据。
3. **子视图**：所有子视图切换不丢失状态（轮询/图表缓冲保留在 remember 中）；离开「视觉→预览」会自动关闭相机（避免假 LIVE）。
4. **错误即出口**：权限缺失、Provider 关闭、相机占用、审计失败均在页面内显示原因与重试按钮，不用 Toast 吞掉。
5. **深链**：`--es screen <NAME>` 直达任意页面（文档/脚本/自动化测试使用）。
6. **返回键**：二级页返回主目的地；主目的地返回退出。

## 7. 无障碍与适配

- 所有图标按钮有 `contentDescription`；可点击区域 ≥44dp。
- 数值使用等宽字体，避免刷新时抖动；长文本统一 `maxLines + Ellipsis`。
- 深色/浅色主题均使用语义色，无硬编码白/黑；状态色对比度经真机截图检查。
- 宽度 ≥720dp 自动切换左侧导航栏（NavigationRail 形态），内容宽度上限 1080dp。
- 系统字体放大/横竖屏切换不丢采集状态（引擎在 Application 作用域）。

## 8. 验收截图索引（`reports/ui_redesign/`）

| 文件 | 内容 |
|---|---|
| `f02_overview.png` | 总览（浅色）：实验状态、预设实验、能力状态 |
| `d01_overview_dark.png` | 总览（深色） |
| `f03_imu_live.png` / `d02_imu_dark.png` | IMU 实时采样（深/浅色，实测 102.4 Hz） |
| `p08_sessions.png` | 历史数据：会话库、筛选、会话卡 |
| `p09_quality.png` / `p12_quality_done.png` | 质量分析：未分析 → 报告已生成 |
| `p07_hardware.png` / `p11_hardware_done.png` | 硬件审计：空状态 → 48 枚传感器证据链 |
| `p13_vision_preview.png` | 视觉：实时预览 28.0 fps、时间戳 REALTIME |
| `p17_gnss_constellation.png` | 定位：卫星天空图（真实星座/SVID） |
| `f05_sessions.png` / `p06_environment.png` | 历史数据/环境传感器 |
| `d03_record_dark.png` | 采集页（深色） |

## 9. 新增页面检查清单

1. 使用 `HeroCard` 给出该页核心结论，不允许一上来就是表单/表格。
2. 所有数字进 `MetricTile/KeyValueRow/DataTable`，说明文字 ≤2 行且用 `Caption`。
3. 子视图用 `SegmentedControl`，整页 `verticalScroll`。
4. 状态用 `LabTone`；图表颜色取 `LocalLabColors.chart`；数值用 `LabType.mono*`。
5. 必须实现 Loading/Empty/Error 三态；错误必须给出重试或下一步。
6. 新页面签名保持 `fun XxxScreen(modifier: Modifier = Modifier)`，不重复画标题栏。
7. 运行 `gradlew :app:lintDebug` 保持 0 error，并通过深/浅色真机截图走查。

## 10. 二期（V1.1）新增页面

> 二期新增 2 个页面入口（融合、相机标定）与 4 个页内页签（多摄并发、专业采集、3D 姿态、本地地图）。
> 所有页签沿用 V1.0 设计系统（HeroCard → LabCard → MetricTile/KeyValueRow/DataTable → 中文降级说明）。

| 入口 | 页面/页签 | 信息架构要点 |
|---|---|---|
| 底部导航第 5 项「融合」 | `FusionScreen` | Hero（实测刷新 Hz、tick 次数、权限、起停）→ 相机预览 → IMU 3D 姿态 → GNSS 本地地图 → 卫星/精度 → 环境光/接近 → 采集计数；所有面板读同一 80 ms 快照；无权限/无 GNSS 时逐面板降级 |
| 视觉 → 页签「专业采集」 | `ProCapturePanel` | 能力徽章（RAW/手动传感器/手动后处理）+ 降级提示 → 相机与格式/全分辨率选择 → 手动参数滑杆（曝光/ISO/AF/MF/数码变焦，范围来自设备能力）→ YUV(无损PNG)/RAW(DNG)/JPEG 三个采集按钮 → 最近采集结果与保存路径 |
| 惯性 → 页签「3D 姿态」 | `Attitude3DView` | 3D 线框机体 + XYZ 轴 + 地平线 + 重力；实线=陀螺积分姿态、虚线=系统旋转矢量参考；夹角/漂移 deg/min/累计漂移曲线；静止零偏校准/重置；缺口与丢弃计数提示 |
| 定位 → 页签「本地地图」 | `LocalMapTab` + `EnuMapView` | 本地米制网格 + 比例尺 + 北向箭头 + 轨迹/当前点/精度圈；双指缩放/拖动/回到轨迹；离线底图导入/选择/删除（SAF） |
| 硬件审计 → 页签「多摄并发」 | `MultiCameraSection` | 「运行审计（含并发 open）」/「声明层审计」/「导出 JSON」；三后置结论 Pill（可用/不可用/证据不足）；相机清单/声明集合/并发 open 探测/每会话分辨率与 FPS/证据与限制 |
| 更多菜单 → 「相机标定」 | `CalibrationScreen` | 采集页（相机/棋盘规格/手动参数/已采帧/IMU-GNSS 元数据）→ calibration.json 导入展示（内方位/外方位/杆臂）→ AR 投影验证（重投影网格叠加 + App 侧 RMS） |

## 11. 二期截图状态

当前开发环境无 Android 设备、无模拟器镜像，二期 UI 截图（融合页/专业采集/3D 姿态/本地地图/多摄审计/标定页）待真机补拍；
V1.0 真机截图仍见 `reports/ui_redesign/` 与 `reports/device_logs/ui_*.png`。
---

## 12. UI V2（V1.2）"Aurora" 商业级重设计

> V1.2 对全部 11 个页面与应用外壳做第二次设计系统级重建：目标是把 V1.1 的「文字堆砌」
> 改为商业级分层界面。完整规范见工程根目录 `UI_V2_DESIGN.md`，实施记录见 `reports/phase2/11_ui_v2.md`。

### 12.1 设计语言

| 维度 | 规则 |
|---|---|
| 画布 | 深色 Midnight 渐变 + mint/indigo/rose 极光晕染；亮色 Porcelain 冷白渐变（`AuroraBackground`） |
| 卡片 | 玻璃表面（微渐变 + 1px 半透明描边 + 22dp 圆角）；**禁止卡片嵌套** |
| 数字 | Display 42–56sp / Mono 大字优先；标签 10–11sp 大写 + 字距 |
| 文案 | 每区块最多 1 行副文案（≤20 字）；长解释只进 `InfoLine` BottomSheet 或折叠卡 |
| 间距 | 区块 26dp（`Space.section`）、卡片内 20dp（`Space.xl`）、页边 20dp（`Space.gutter`） |
| 标签 | 每卡 chip ≤2；同质数据 2 列网格；明细表折叠保留 |

### 12.2 外壳

- 背景：`AuroraBackground` 全屏渐变 + 光晕（页面根节点不再自绘不透明背景）。
- 顶栏：透明渐变遮罩 + 品牌 mark + 页面标题/副标题 + 录制胶囊 + 「更多」菜单（环境/硬件/历史/质检/标定）。
- 底部导航：**悬浮胶囊栏**（半透明 navSurface、描边、999 圆角）；选中项 mint 胶囊底 + 高亮图标/文字；共 6 个目的地（总览/惯性/定位/视觉/融合/采集）。
- ≥720dp：左侧 rail 同步新样式；内容区宽度上限 1080dp。
- 页切换：180/120ms 淡入淡出。

### 12.3 新增/升级组件（`ui/components`）

| 组件 | 用途 |
|---|---|
| `AuroraBackground` | 全局画布 |
| `HeroPanel` | 页面 Hero：eyebrow + 结论标题 + 大数字/环 + 状态 + 主操作 |
| `StatRing` | 环形进度（审计完成度、精度、健康度、存储） |
| `DisplayStat` | 大数字 + 单位 + 可选 MiniSparkline |
| `ActionTile` | 图标动作入口（快捷实验） |
| `MiniSparkline` | 无坐标轴趋势线 |
| `InfoLine` | 单行提示，点击弹详情 BottomSheet（长文专用） |
| `SectionHeader` / `ChipRow` / `TagChip` / `TrendBadge` / `GlassDivider` / `PillAction` | 版式与操作 |
| 升级 | `LabCard` 玻璃卡、`HeroCard` 渐变光晕、`SegmentedControl` 胶囊、`MetricTile`、`LabButton` 渐变胶囊、`KeyValueRow`、`InfoNote`、`EmptyState`、`DataTable`、`ScreenIntro` |

### 12.4 每屏信息架构（摘要）

| 屏 | Hero 结论 | 主体 | 默认折叠（长文/明细） |
|---|---|---|---|
| 总览 | 实验状态 + 能力就绪环 + 传感器/存储 | 4 个 ActionTile 快捷实验、最近会话卡、能力 TagChip | 权限/探测/隐私说明 |
| 惯性 | 实测频率 + 采集状态 | 各通道 2×2 大数字 + 迷你趋势、波形、姿态、3D 姿态、通道详情 | 通道配置（BottomSheet）、厂商私有探测、渲染说明 |
| 定位 | 定位状态 + hAcc 环 + 卫星数 | 位置大数、天空图/C-N0、原始观测开关、ENU 地图/底图导入、能力 | 原始计数/时钟/能力位图/时间基准 |
| 视觉 | 预览状态 + 实测帧率 | 全宽预览/快门、最近采集缩略图、相机能力折叠 | 每镜头参数、时间戳/单帧限制说明 |
| 融合 | 实测刷新率 + 运行状态 | 相机/IMU3D/GNSS 地图/卫星/环境/采集计数 6 面板 | 面板说明与诚实边界 |
| 采集 | 录制状态 + 大字计时 | 会话指标 3 大数、通道计数表、最近文件 | 采集配置（BottomSheet）、会话文件结构 |
| 环境 | 环境光 lux 大数 | 接近/气压/温度/湿度 2×2、光强波形、最近上报时间线 | 通道能力/事件语义 |
| 硬件审计 | 审计结论 + 传感器收到率环 | 证据分级、相机/GNSS/连接性/权限摘要、7 页签 | 全量传感器表、相机逐台参数、多摄证据、能力位图 |
| 历史数据 | 会话数/总大小 | 会话列表卡（指标 + 导出/删除） | ZIP/文件结构说明 |
| 质量分析 | 健康通道环 + 结论 | 3 张 MiniSparkline（采样率/间隔/零偏）、异常事件列表 | 通道统计表、完整性事件、判定口径 |
| 相机标定 | 三步进度环 + 上下文主按钮 | 采集/导入/AR 三页签主卡 | 棋盘规格、手动词条、内外参全表、AR 对比表 |

### 12.5 UI V2 截图

- 真机截图目录：`reports/ui_v2/device/`（暗色 + 亮色双主题；生成脚本 `tools/ui_v2_shots.ps1`）。
- 截图状态：**待真机连接后补齐**（开发环境无设备时优先保证编译/测试/Lint 通过）。
---

## 13. V1.3 账号页与双发行

| 项 | 说明 |
|---|---|
| 入口 | 右上「更多」→「账号」；online 顶栏账号状态 chip（未登录/已登录/PRO）可直达 |
| offline | Hero「离线版」+ 能力对比 + 隐私说明；无登录表单、无网络请求、无 INTERNET 权限 |
| online 未登录 | 登录/注册分段控件、邮箱/密码/显示名、中文错误提示、「注册≠自动授权」说明 |
| online 已登录 | HeroPanel（账号/套餐/到期/设备数）→ 授权状态（验签结果/功能 chips/离线宽限）→ 设备列表 → 账号信息与退出登录 |
| 授权 | 服务端签发 sigv1 entitlement；客户端内置公钥 RSA-PSS 验签，平台/过期/签发方校验；断网用缓存至 exp（默认 7 天） |
| 设计规范 | 沿用 Aurora 组件与间距；长说明进 InfoLine/折叠，不铺文字 |
