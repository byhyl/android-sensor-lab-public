# Entitlement Token 格式（客户端校验）

服务端在 POST /v1/license/validate 返回：

sigv1.<base64url(payload_json)>.<base64url(RSA-PSS-SHA256 signature)>

payload 为 UTF-8 JSON，键排序、无空格（服务端 canonical 序列化）。

## payload 字段

| 字段 | 类型 | 说明 |
|---|---|---|
| v | int | 格式版本，当前 1 |
| iss | string | 固定 sensorlab |
| sub | int | 用户 ID |
| email | string | 账号邮箱 |
| plan | string | offline / standard / pro |
| features | string[] | 功能集合，客户端按此做门禁 |
| device_id | int/null | 绑定的设备 ID |
| platform | string | pc / android |
| app_version | string | 客户端版本 |
| iat | int | 签发时间（Unix 秒） |
| exp | int | 过期时间（Unix 秒），离线宽限期 |

## 客户端校验步骤

1. 用内置公钥（/v1/license/public-key 导出，构建时固定）验签；
2. 检查 exp > 当前时间（允许少量时钟偏移，如 5 分钟）；
3. 比对 platform、device 指纹（若本地有设备 ID）；
4. 通过则缓存到本地安全存储，离线可用至 exp；
5. 到期前调用 refresh/validate 刷新（联网时）。

## 安全注意

- 公钥可公开，私钥只存在服务端 data/keys（不入 git、不进安装包）；
- 客户端不得仅凭 plan 字符串放行，必须验签；
- 离线宽限期不要设置过长（默认 7 天，可配置）。
