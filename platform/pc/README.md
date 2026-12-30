# SensorLab PC Client（MVP 壳）

当前目标：验证「登录 → 个人中心 → 授权校验 → 传输中心占位」链路，后续并入 RSTao PySide6 工作台。

## 运行

使用 RSTao conda 环境（已含 PySide6/pycryptodome/pytest）：

~~~powershell
cd ./platform
python -m pytest pc/tests -q -p no:cacheprovider
python -m pc.smoke_ui
python -m pc.main
~~~

启动后先在「服务器地址」填入平台 API（本机开发：http://127.0.0.1:8000；线上服务器使用 https://api.example.invalid）。
管理员在服务器上用 CLI 为账号授权后，个人中心可看到套餐/功能/到期；点击「在线校验授权」会拉取签名 entitlement 并在本地验签。

## 打包 Windows EXE

~~~powershell
powershell -NoProfile -ExecutionPolicy Bypass -File pc\build_exe.ps1
# 产物：release/pc-dist/SensorLabPC/SensorLabPC.exe
~~~

- PyInstaller one-folder，PySide6/pycryptodome 自动收集；
- 首次运行会在 %APPDATA%/SensorLabPC 生成配置与 token；
- release 目录不属于仓库，需单独备份/分发。

## 已实现（P3 后）

- P0 基础设施：
  - pc/app/core/tasks.py：RunContext / TaskBase / TaskResult / 取消语义；
  - pc/app/workspace/runs.py：run.json（sensorlab.run/v1），输出哈希/工具版本/原子写；
  - pc/app/processing/plugin.py：ProcessingPlugin + PluginRegistry；
  - pc/app/io/sources.py：DatasetSource + ZipSource/AdbSource，统一导入接口。
- P3 D 云存储：
  - pc/app/io/storage.py：StorageProvider + LocalFolder/WebDAV + OSS/Baidu 骨架；
  - pc/app/io/cloud_sync.py：打包上传/下载导入/sync_log；
  - 传输中心 D 卡片（本地文件夹/WebDAV，OSS/Baidu 显示待配置）。
- P2 B 局域网：
  - pc/app/io/lan_source.py：LanClient/LanSource（手机 HTTP 服务，下载 ZIP → import_zip）；
  - 传输中心新增 B 卡片（IP/端口/访问码、远程列表、勾选导入）。
- P1 处理闭环：
  - pc/app/runtime/task_runner.py：QThreadPool 后台运行 + RunStore/RunContext/取消；
  - pc/app/processing/builtin/quality.py：质量摘要插件（quality_summary/v1）；
  - 数据集页（manifest/回执浏览）与处理中心页（运行/进度/历史/打开 run）。
- 现有功能：

- 登录/注册对话框，登录后 token 持久化（%APPDATA%/SensorLabPC/session.json）
- 个人中心：账号、套餐/功能/到期、设备列表、在线校验授权、修改密码、退出登录
- 传输中心：
  - **A. USB/ADB**：自动发现已授权设备，列出手机 sessions/calibration 数据集，勾选导入（adb pull + 项目库 + SHA-256 导入回执）
  - **C. ZIP**：导入手机 SAF 导出的会话 ZIP，路径穿越校验、自动识别 session/calibration、生成 import_receipt.json
  - 已导入数据集表格（类型/来源/大小/时间），打开项目目录
  - B/D（局域网/云存储）仍为规划占位
- 项目库：默认 %APPDATA%/SensorLabPC/projects，可用 SENSORLAB_PROJECTS 或配置 project_root 覆盖
- entitlement sigv1 本地验签（RSA-PSS，公钥首次在线获取后缓存；生产构建应固化公钥）
- 无第三方网络库（urllib），只依赖 PySide6 + pycryptodome

## 待办（下一步）

- 数据浏览/质检页（读取项目库里的 manifest/CSV/图像）
- B 局域网与 D 云存储适配器
- 并入 RSTao PySide6 工作台（workspace 化）
- 自动更新（签名清单 + OSS）
- 服务器地址/公钥在安装包构建期固化，避免 TOFU 风险
