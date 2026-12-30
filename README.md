# Android Sensor Lab · 2.0 Beta 1

SensorLab 用 Android 手机采集视频、IMU、GNSS 和环境传感器数据，也支持步行轨迹记录、三维稀疏建图和已建路线的实景引导。适合做室内外走测、传感器标定和算法验证。

[走测清单](docs/beta1-field-check.md) · [数据格式](DATA_FORMAT.md) · [时间戳规范](TIMEBASE.md) · [桌面端与服务端](platform/README.md)

> 障碍提示可能漏报，请在安全场地测试，切勿依赖它避障。

## 从源码安装

本仓库仅提供源码，建议先构建离线版。更换签名前请备份本地会话与地图。自建在线版需要配置服务地址，并把自己的授权验证公钥放在 `app/src/main/assets/entitlement_public.pem`。私钥只保存在服务端。请勿提交采集数据、日志或签名材料。

| 版本 | 网络与账号 | 适用场景 |
| --- | --- | --- |
| Online | 支持邮箱账号、设备与模块授权、更新检查、OpenStreetMap 在线底图和局域网传输 | 联网走测、设备管理、向电脑传输会话 |
| Offline | 不声明网络权限，关闭账号和局域网服务 | 离线采集、本地轨迹查看 |

最低系统为 Android 8.0（API 26）。两版共用包名，不能并排安装。在线版可在「我的」查看账号与模块权限。相机、精确位置和身体活动权限按功能申请，实际能力取决于手机硬件和系统支持。

## 第一次走测

### 记录室内外连续轨迹

1. 在「导航」选择「室内外自动 · IMU + GNSS」，按实际步长设置米数。只需要相对轨迹时可选「室内轨迹」。
2. 在普通轨迹页开始时，平拿手机、底边朝前。在「全屏视觉导航」内点击「轨迹」开始时，竖持手机、后置镜头朝前。
3. 从室内走到室外。首次获得有效 GNSS 定位后，应用按航向把之前的相对轨迹对齐到本地东、北、天坐标系（ENU）。可切换「连续轨迹」和「定位前原始轨迹」检查对齐结果。
4. 信号弱或中断时，应用按步长与航向推算。信号恢复后逐步校正。虚线表示步行推算，紫色线表示通过质量检查的 GNSS 观测。
5. 停止轨迹后，在离开页面或新建轨迹前导出 CSV。页面最多保留最近 4,000 个连续轨迹点。

首次定位前的地理位置由步行轨迹反推。CSV 中 `estimated` 是连续估计，`before_anchor` 是首次定位前的原始相对轨迹，`gnss` 是 GNSS 对照。前两者有重叠，统计里程时不要相加。

### 建图、保存与实景引导

1. 打开「导航 → 全屏视觉导航」，保持手机静止约 1 秒。将后置镜头稍微朝下，让有纹理的地面进入画面。平面估计假设镜头离地约 1.4 米。
2. 缓慢行走，打开「图层」查看匹配点数、处理频率、姿态时间差与定位状态。点击「三维地图 · 保存 / 加载 / 导航」，拖动旋转视图，双指缩放。
3. 在三个本地存档位中选择一个并保存。需要在电脑查看点云时选择「导出 PLY」。**PLY 只含三维点坐标**，恢复导航需要包含路线、关键帧和回环关系的应用内存档。
4. 再次进入时加载存档，对准建图时拍过的地面。若提示场景重复，换到纹理更独特的位置。定位丢失时路线会隐藏。
5. 路径至少有四个节点后，拖动滑块选择黄色目标点，点击「导航到选中点」。也可以在取景页选择「原路返回」。

规划只沿已记录的路径和已接受的回环连接进行。视觉地图使用独立局部坐标，不能直接把经纬度设为实景目的地。新建或加载地图前请保存当前成果。

## 采集与科研数据

「采集」用于配置传感器与录制方案，「空间」用于管理采集会话。在全屏取景中点击「录像」可同步记录视频、加速度和角速度。录像、步行轨迹和视觉地图分别管理，保存录像后仍需单独保存地图和导出轨迹。

| 数据 | 用途与说明 |
| --- | --- |
| 会话 ZIP | 包含会话清单、设备能力、时间基准和所选通道数据，详见 [DATA_FORMAT.md](DATA_FORMAT.md) |
| IMU 与 GNSS | 支持姿态查看、卫星与定位诊断。原始观测能力因机型而异，时间对齐见 [TIMEBASE.md](TIMEBASE.md) |
| 相机与标定 | 支持多摄能力检查、手动参数和标定采集，见 [标定格式](CALIBRATION_FORMAT.md) 与 [标定工具](tools/calib) |
| 步行轨迹 CSV、点云 PLY | 分别用于轨迹分析和本地三维点云查看。两者坐标系独立，叠加前需配准 |

## 从源码构建

安装 JDK 25、Android SDK Platform 37、NDK 27.2.12479018 和 CMake 3.22.1。项目使用 Gradle 9.6.0 Wrapper。在 Android Studio 设置 SDK 路径，或配置 `ANDROID_HOME`。版本以 [应用构建配置](app/build.gradle.kts) 为准。

在仓库根目录运行以下命令。Windows PowerShell 将 `sh gradlew` 替换为 `.\gradlew.bat`。

```sh
# 离线版
sh gradlew :app:assembleOfflineDebug

# 在线版与 JVM 测试
sh gradlew :app:assembleOnlineDebug :app:testOnlineDebugUnitTest
```

在线版自建服务可通过以下 Gradle 属性指定 HTTPS 地址。请把示例域名替换为实际服务地址，详见 [在线更新说明](docs/ONLINE_UPDATE.md)。

```sh
sh gradlew :app:assembleOnlineDebug -Psensorlab.accountApiBase=https://api.example.org -Psensorlab.updateManifestUrl=https://api.example.org/updates/online.json
```

生成的 APK 位于 `app/build/outputs/apk/online/debug/` 或 `app/build/outputs/apk/offline/debug/`。在有 C++17 编译器的 Linux 或 macOS 上，可单独验证原生位移求解器。

```sh
c++ -std=c++17 app/src/main/cpp/walk.cpp app/src/test/cpp/walk_test.cpp -o /tmp/sensorlab-walk-test
/tmp/sensorlab-walk-test
```

## 实现与验证范围

- [视觉导航与地图](app/src/main/java/com/sensorlab/android/ui/trajectory) 使用角点跟踪、多帧三角化、关键帧匹配和固定首节点的平移图优化。地图最多保存 500 个路径节点、100 个关键帧和 8,000 个三维点。
- [C++ 位移求解器](app/src/main/cpp/walk.cpp) 使用系统姿态和已跟踪的三维点估算平移。观测不足时尝试平面估计。相机时间源无法确认时停用 IMU 预积分。完整六自由度紧耦合优化仍在开发中。
- [步行轨迹](app/src/main/java/com/sensorlab/android/sensor/trajectory/PedestrianTrack.kt) 独立处理步态、航向、GNSS 观测质量、延迟定位与信号恢复。

[架构说明](ARCHITECTURE.md) · [接口参考](API_REFERENCE.md)
