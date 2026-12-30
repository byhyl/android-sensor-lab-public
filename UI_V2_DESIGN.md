# UI V2 — 商业级设计规范（"Aurora" 设计语言）

> 目标：去掉「文字堆砌」，做**商业级**移动应用质感（对标 Headspace / Whoop / Linear / Apple Fitness 的信息层级），
> 同时保留科研平台的数据诚实与全部功能。仅改视觉与信息架构，不改数据/行为/文案事实。

## 1. 六条硬规则（最重要）

1. **一卡一主题**：一个卡片只表达一个结论/一组同质数据；禁止"标题+副标题+若干说明+chip 行+注脚"的堆叠。
2. **文案最多一行**：每个区块最多 1 行副文案（≤20 字）。长解释全部收进 **「ⓘ」详情 BottomSheet** 或折叠区，默认不可见。
3. **数字优先**：核心数字用 Display 字体（40–56sp）或 24–28sp，标签用 10–11sp 大写/小字；用户 1 秒内看到结论。
4. **≤2 个标签**：每张卡内 chip/标签 ≤2 个；状态用一个语义色点/胶囊表达，不重复描述。
5. **禁止卡片嵌套**：卡片内不再放 card；用 divider / 间距 / 浅色底分组。
6. **留白节奏**：区块间距 24–28dp，卡片内边距 20dp，行高 ≥44dp；宁可少放内容，不要挤。

## 2. 色彩（暗色优先，双主题）

### 暗色 "Midnight"
- 画布：`#05070B → #0A0E13` 垂直渐变 + 极光晕染（mint 10%、indigo 8% 径向，模糊感）
- 卡片：`#101720 → #0D131B` 微渐变，边框 `#233145`（α .6），圆角 22dp
- 主文字 `#F2F6FF`，次文字 `#8FA1B8`，弱文字 `#5D6E85`
- 强调色：mint `#5FF3C8`（主）、cyan `#57C7FF`、violet `#B49CFF`、amber `#FFC670`、rose `#FF7A8A`
- Hero 渐变：`#12352C → #0C1218`（带 mint 光晕）

### 亮色 "Porcelain"
- 画布：`#F4F6F9 → #EDF2F8` 渐变 + 极淡 mint 光晕
- 卡片：`#FFFFFF`（α .92），边框 `#E3E9F2`，柔和阴影 8dp/4%
- 主文字 `#0E1722`，次文字 `#607089`，弱文字 `#8A98AC`
- 强调色：emerald `#0E8F6B`、blue `#1673C9`、violet `#6A4CF5`、amber `#B26A00`、rose `#C43D4F`

## 3. 字体

| 层级 | 字号/字重 | 用途 |
|---|---|---|
| Display | 40–52sp / 600，-1.5 字距 | Hero 主数字（Hz、可观测星数、文件数） |
| Headline | 22sp / 600 | 页面标题、卡片主结论 |
| Title | 16sp / 600 | 区块标题 |
| Body | 14sp / 400，行高 20 | 正文（尽量少） |
| Label | 11sp / 500，大写，+0.8 字距 | 字段名、单位、eyebrow |
| Mono | 26/20/13sp，tabular | 实时读数、数值 |

## 4. 组件（由 Lead 提供，直接使用，勿改）

- `AuroraBackground { content }`：全局画布（LabRoot 已接入）
- `HeroPanel(eyebrow, title, subtitle?, status?, actions?, content?)`：页面 Hero（渐变+光晕+大数字）
- `StatRing(progress, center, label, tone, size)`：环形进度（审计得分/存储/录制进度/定位精度）
- `ActionTile(icon, title, caption?, tone, onClick)`：图标主导的动作入口（≤6 个字标题）
- `MiniSparkline(values, tone, modifier)`：迷你趋势线（无坐标轴）
- `InfoLine(text, detail, tone)`：一行提示，点击弹出详情 BottomSheet（长文专用）
- `SectionHeader(title, actionLabel?, onAction?, icon?)`：区块头（右侧为「全部/详情」文本按钮）
- `MetricGrid(columns=2/3, content)`：统一网格容器
- `DisplayStat(label, value, unit?, tone?, spark?)`：大数字统计块
- `ChipRow(items)` / `TagChip(text, tone)`：标签行（≤2）
- 已升级：`LabCard`（玻璃卡片）、`HeroCard`、`MetricTile`、`SectionTitle`、`SegmentedControl`（胶囊）、`LabButton`（渐变主按钮）、`StatusPill`、`PillChip`、`DataTable`、`EmptyState`、`CollapsibleCard`
- 信息架构：长文 → `InfoLine`/`CollapsibleCard`；技术细节默认折叠；空状态必须给主行动按钮。

## 5. 动效

- 页面切换：fade+slide 8dp，220ms ease-out；
- 按钮/卡片按压：scale 0.98 + 亮度变化 120ms；
- 数字更新：`animateFloatAsState`/`animateIntAsState` 平滑；
- 图表出现：1 次 600ms 描边动画；
- Live 状态：呼吸点（已有）+ 状态色，不做弹跳。

## 6. 各屏信息架构（先删后加）

| 屏 | 顶部 Hero（1 个结论） | 主体（2–4 个卡片） | 收进折叠/详情 |
|---|---|---|---|
| 总览 | 设备就绪 + 3 个关键数（传感器/相机/存储环形） | 快捷动作 2×2（图标+6 字内）、最近会话 1 张 | 能力清单、运行时探测说明 |
| 惯性 | 实时主数值 3 个大数字 + 运行按钮 | 三轴迷你趋势 ×3、姿态摘要 | 通道选择/频率（BottomSheet「配置」）、注册细节 |
| 定位 | 位置/精度环形 + 卫星数 | 天空图、定位摘要 2×2 | 原始观测/时间基准/能力审计（折叠） |
| 视觉 | 全宽预览卡（相机状态+快门） | 采集记录横向缩略图 | 相机能力、专业采集参数（页签保留） |
| 融合 | 刷新率+状态 | 相机/IMU/GNSS/环境 2×2 面板（每格一个可视化） | 各面板说明 |
| 采集 | 录制环 + 主按钮 | 会话计数 3 个、通道摘要 | 配置项（BottomSheet） |
| 环境 | 光强大数字 | 接近/气压/温度/湿度 2×2 | 事件型说明 |
| 硬件审计 | 48 传感器·25 收到（环形得分） | 证据分级 4 格、相机/GNSS 摘要 | 全量传感器表、连接性/权限（页签保留） |
| 历史数据 | 会话数/总大小 | 会话列表卡片（首行+指标+导出/删除图标） | 文件结构细节 |
| 质量分析 | 质量总分环形 | 采样率/间隔/零偏 3 个 MiniSparkline | 完整性事件表、原始指标 |
| 标定 | 三步进度（采集/导入/AR） | 当前步骤主卡 | 棋盘规格/手动参数说明 |

## 7. 验收

- 真机截图 1 屏 1 结论可读；长文本默认不可见；卡片无嵌套；双主题（深/浅）均成立；
- `compile` 通过、`test` 通过、`lint` 0 error；不得新增依赖；不得改动数据/功能/文案事实。
