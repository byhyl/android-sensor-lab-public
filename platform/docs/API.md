# SensorLab Platform API（MVP v0.1）

Base URL 开发：http://127.0.0.1:8000
生产：https://api.<domain>（HTTPS 必须）

## 0. 约定

- JSON 请求/响应；时间格式 UTC：YYYY-MM-DD HH:MM:SS
- 认证：Authorization: Bearer <access_token>
- access token 15 分钟（可配置），refresh token 30 天，刷新时轮换
- 管理员：users.role = admin；由 CLI 创建，无支付/订阅，仅在线授权

## 1. 认证

### POST /v1/auth/register/email-code

请求：{email}；状态 200 表示请求已受理。验证码为 6 位，有效期 10 分钟，同一邮箱 60 秒内不可重发，最多试错 5 次。发送与提交按来源 IP 和邮箱分别限流。

### POST /v1/auth/register

请求：{email, password, display_name, email_code}，密码 12 至 256 位。验证码在创建账号的同一事务内消费。注册立即生效，初始权限为空。

响应：{user, tokens:{access_token, refresh_token, token_type, expires_in}, device_id:null}

### POST /v1/auth/password-reset/email-code · POST /v1/auth/password-reset

使用独立的验证码重置已验证邮箱的普通账号。发送请求 {email}，重置请求 {email, password, email_code}。成功后撤销旧登录凭据。管理员密码使用服务端 CLI 管理。

### POST /v1/auth/login

请求：{email, password, device:{name, platform, fingerprint_hash}?}
响应：{user, tokens, device_id, entitlement:{licensed, plan, features, expires_at}}
说明：device 可选；提供时自动绑定/更新设备。

### POST /v1/auth/refresh

请求：{refresh_token}
响应：{tokens, user, device_id}
说明：旧 refresh 立即作废（轮换）。

### POST /v1/auth/logout

请求：{refresh_token}；响应：{ok:true}

## 2. 个人中心/设备

### GET /v1/me

响应：{user, entitlement, devices[]}
entitlement：{licensed, plan, features[], expires_at}

### GET /v1/devices

响应：{devices:[{id, name, platform, fingerprint_hash, last_seen_at, created_at, revoked}]}

### POST /v1/devices

请求：{device:{name, platform, fingerprint_hash}}
响应：{device}

### DELETE /v1/devices/{id}

响应：{ok:true}；解绑后旧设备无法再校验授权。

## 3. 授权

### GET /v1/license/plans

返回内置套餐：offline / standard / pro（仅功能集合定义；最终授权由管理员按账号授予）。

### GET /v1/license/public-key

返回 PEM 公钥（客户端内置，用于离线验签）。

### POST /v1/license/validate

请求：{device_id?, platform, app_version}
响应：{
  valid:true,
  entitlement:"sigv1.<payload_b64url>.<signature_b64url>",
  plan, features[], expires_at, offline_grace_days
}
错误：403（无授权/账号禁用）、400（设备不属于该账号）

entitlement payload（客户端验签后读取）：
{
 v:1, iss:"sensorlab", sub:user_id, email, plan, features[],
 device_id, platform, app_version, iat, exp
}
签名：RSA-PSS-SHA256（3072-bit 服务器密钥）；客户端只内置公钥。

## 4. 更新

### GET /v1/updates/latest?platform=windows&channel=stable&current_version=1.0.0

响应：{update_available:bool, latest:{version,url,sha256,notes,signature,published_at,platform,channel}}
签名对象为 {platform,channel,version,url,sha256,notes,published_at}；客户端验签后再下载。
安装包放 OSS/CDN，API 只返回清单。

## 5. 管理 API

管理员从网页或 App 管理员入口使用独立会话。普通会话的 Bearer（含管理员账号从普通登录获得的令牌）无法访问管理接口。

- POST /v1/admin/auth/login 请求 {email, password}，返回 {access_token, user}。令牌有效期 15 分钟。
- GET /v1/admin/auth/me 检查管理会话；POST /v1/admin/auth/logout 撤销会话。
- GET /v1/admin/module-requests 查看待处理与最近审核记录。
- POST /v1/admin/module-requests/{id}/review 请求 {approved, reason}。拒绝原因必填。批准会在同一事务内授予该模块并记录审核历史。

### 用户模块申请

- GET /v1/module-requests 返回本人待处理及最近的申请，字段包括 id、feature、purpose、status、reason。
- POST /v1/module-requests 请求 {features, purpose}，同一模块最多保留一条待审核申请。
- POST /v1/module-requests/{id}/withdraw 可撤回本人的待审核申请。

### 用户、设备及运维

- GET /v1/admin/stats（用户/授权/设备/旧授权/更新统计 + 最近审计）
- GET /v1/admin/users?query=&limit=
- POST /v1/admin/users
  请求：{email, password, display_name?, role?}；role=user/admin，仅管理员
- GET /v1/admin/users/{id}（含 entitlement 记录与设备）
- POST /v1/admin/users/{id}/grant
  请求：{plan:"standard", features:["core","calibration"], expires_at:"2027-01-01T00:00:00Z"?, note?, replace?}
  说明：expires_at 为空表示长期；管理界面使用 replace=true 保存完整模块集合。此时空集合会撤销全部模块。
- POST /v1/admin/users/{id}/revoke
  请求：{reason}；撤销该用户所有生效授权
- POST /v1/admin/users/{id}/disable
  请求：{disabled:true|false, reason?}；禁用会吊销 refresh token；不能禁用自己/最后一个管理员
- POST /v1/admin/users/{id}/role
  请求：{role:"user"|"admin"}；不能撤销自己的管理员角色
- POST /v1/admin/users/{id}/reset-password
  请求：{new_password}；至少 8 位，吊销全部会话
- DELETE /v1/admin/users/{id}
  删除用户及其授权/设备（不能删除自己/最后一个管理员）
- POST /v1/admin/users/{id}/delete
  同 DELETE（Web 控制台使用；部分网络会重置 DELETE 方法）
- GET /v1/admin/devices?query=&limit=
- DELETE /v1/admin/devices/{id}
  解绑设备
- POST /v1/admin/devices/{id}/unbind
  同 DELETE（Web 控制台使用）
- GET /v1/admin/updates
- POST /v1/admin/updates
  请求：{platform, channel, version, url, sha256, notes}
- POST /v1/admin/import-rstao
  请求：{path:"C:/.../activation.db"}（服务端本地路径；仅管理员）
- GET /v1/admin/audit?limit=

## 6. RSTao 旧授权迁移

### POST /v1/legacy/redeem

请求：{
  kind:"activation_code" | "license_key",
  secret:"旧激活码 或 RSTAO-LIC-v2...",
  email, password, display_name?
}
响应：{user, account_created, tokens, entitlement, legacy:{kind, ref, entitlement_id}}

规则：
- 旧激活码：需先由管理员导入旧 activation.db；按码的 max/expire/active 校验；一码只绑定一个账号。
- 旧签名授权：服务端用 RSTao 内置公钥验签；授权未过期才可迁移；同一授权不能绑定第二个账号。
- 已存在的邮箱需密码正确，防止把旧授权绑到他人账号。
- 旧用户迁移策略（机器码绑定/换机）由管理员在后台确认，MVP 不做自动换绑。

### GET /v1/legacy/import-status

返回已导入的旧激活码/旧授权数量。

## 7. 错误格式

{"detail": "中文可读原因"}；HTTP 状态码：400/401/403/404/409/500。

## 8. 上线前必须补

- HTTPS + Nginx 反代；CORS 收紧
- 限流/防爆破（Redis）、邮箱验证、密码强度、审计告警、备份
- PostgreSQL 迁移（当前 SQLite 为 MVP）
- 管理后台 Web（当前 CLI + API）
- 隐私政策/用户协议/注销与数据删除接口产品化
## 上线配置

账号服务继续使用原 SQLite 数据目录和签名密钥，部署前做好备份。启动时会创建新表。请先在账号服务的环境文件中配置隐式 TLS 邮件服务的 `SENSORLAB_SMTP_HOST`、`SENSORLAB_SMTP_PORT`（默认 465）、`SENSORLAB_SMTP_FROM`，以及服务商要求的 `SENSORLAB_SMTP_USER`、`SENSORLAB_SMTP_PASSWORD`。新注册使用新版客户端；已注册的用户可继续登录。旧授权迁移也需要先拥有账号。

切换后，管理员从 HTTPS 的 `/admin/` 或 App「账号 → 管理员入口」登录。App 与网页使用同一套界面和 API。
