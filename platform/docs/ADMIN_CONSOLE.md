# 管理后台（账号授权管理系统）

> 面向管理员的 Web 控制台：直接管理平台服务器上的账号、授权、设备、更新与迁移数据。
> 入口：账号服务的 HTTPS `/admin/`，或 App「账号 → 管理员入口」。

## 1. 登录

- 使用管理员邮箱和密码登录。
- 网页与 App 管理入口使用独立管理会话，有效期 15 分钟，手动退出即撤销。普通客户端登录无法访问管理接口。
- App 和网页共用后台界面，账号和授权数据来自同一个数据库。

## 2. 功能

| 页面 | 能力 |
|---|---|
| 仪表盘 | 用户数、已授权用户、活跃设备、旧版授权码、已发布更新；最近操作 |
| 用户管理 | 搜索、新建用户、授权（套餐/功能/到期/备注）、撤销授权、查看详情（授权记录+设备）、禁用/启用、重置密码、角色升降、删除用户 |
| 模块申请 | 查看用途，逐项批准或填写原因拒绝。批准会立即写入模块权限 |
| 设备管理 | 查看全部设备（含所属用户、平台、最近使用），解绑设备 |
| 审计日志 | 管理员操作审计（谁、何时、对谁、做了什么、payload） |
| 更新发布 | 发布 Windows/Android 客户端版本（平台/通道/版本/URL/SHA-256/说明），查看已发布列表 |
| RSTao 迁移 | 输入服务器本地 activation.db 路径，导入旧激活码/旧 RSA 授权 |

## 3. 账号/授权模型

- 无支付、无订阅：管理员直接给用户账号开通/撤销授权。
- 授权内容：plan（offline/standard/pro）+ features（core/calibration/quality/reports/gnss_ppk/ins_fusion）+ 到期时间（可长期）。
- 用户在客户端在线校验后获得签名 entitlement，客户端离线验签；断网可用缓存至到期。
- 禁用用户会吊销其 refresh token；重置密码同样吊销全部会话。
- 至少保留一个管理员；不能禁用/删除自己的账号；不能撤销自己的管理员角色。

## 4. 主要 API

全部挂在 /v1/admin 下，需 Bearer admin token：

- GET /stats
- GET /users?query=&limit=
- POST /users {email,password,display_name,role}
- GET /users/{id}
- POST /users/{id}/grant {plan,features,expires_at,note}
- POST /users/{id}/revoke {reason}
- POST /users/{id}/disable {disabled,reason}
- POST /users/{id}/role {role}
- POST /users/{id}/reset-password {new_password}
- DELETE /users/{id}（Web 端用 POST /users/{id}/delete，避免部分网络重置 DELETE）
- GET /devices?query=&limit=
- DELETE /devices/{id}（Web 端用 POST /devices/{id}/unbind）
- GET /updates
- POST /updates
- POST /import-rstao {path}
- GET /audit?limit=

静态前端：server/admin_web/index.html + app.css + app.js（无构建、无第三方依赖），由 FastAPI 挂载在 /admin。

## 5. 安全说明（内测）

- 当前 HTTP 明文：管理员密码/token 会明文传输。正式使用前必须上 HTTPS（域名 + ICP + certbot），并用安全组把 80 端口限制为管理员出口 IP。
- 管理后台静态页面公网可达（登录后才可调用 API）；无人访问时也建议 Nginx 加 IP 白名单或 basic auth。
- 尚未做：2FA、登录限流、管理员操作二次确认、审计日志长期归档。
- 实测发现部分公网链路会重置 HTTP DELETE 请求，因此 Web 控制台删除/解绑使用 POST 别名；API 同时保留 DELETE。
- 注册接口当前开放，正式运营前加邀请码/验证码、邮箱验证、限流。

## 6. 验证记录（2026-12-03）

- 本机集成测试 6 项通过（含后台创建用户/授权/禁用/重置密码/角色/设备解绑/删除/审计/静态页）。
- 云端已部署：/admin/ 返回 200；admin 登录 + stats/users/devices 接口正常（stats: users=2, licensed=2, devices=3, admins=1）。

## 7. 界面与交互（2026-12-03 v3 重做）

针对「操作密集、信息层级不清」的问题，控制台做了 v3 重做：

- **用户列表**：头像 + 邮箱/显示名分层；授权状态/到期直接展示；「开通授权/调整授权」为主按钮，低频操作收进「⋯」菜单，避免一行 6 个按钮。
- **筛选与搜索**：用户支持 全部/已授权/未授权/已禁用/管理员 快捷筛选；设备支持 全部/已绑定/已解绑；搜索自动防抖。
- **授权弹窗**：套餐卡片（离线/标准/专业）、功能芯片多选、7 天/30 天/1 年/长期快捷有效期 + 自定义时间；默认值自动带出当前授权。
- **用户详情抽屉**：右侧滑出，展示账号、授权记录（含功能 chips/到期/状态）、设备列表，可直接授权、重置密码、禁用、解绑设备。
- **设备页**：平台徽章、最近使用相对时间、指纹摘要，一眼区分已绑定/已解绑。
- **审计日志**：英文 action 全部映射为中文（开通授权/重置密码/解绑设备等），可按授权/用户/设备/版本筛选，payload 悬停查看。
- **新建用户/重置密码**：内置随机密码生成器，密码可见切换。
- **其他**：加载态、空状态、统一 toast、取消/删除二次确认、Esc/遮罩关闭、移动端自适应。
- 静态资源加版本号（app.css?v=3 / app.js?v=3），部署后强制刷新即可看到新界面。
