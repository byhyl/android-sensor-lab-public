# 在线版更新与模块授权

首个带内置更新的版本是 1.6.0（versionCode 8）。已安装的 1.5.0 需要手动覆盖安装一次。包名保持 `com.sensorlab.android`，正式更新链须沿用原正式签名。旧版卸载会影响本地数据，升级验收应验证同签名覆盖和已有会话读写。

## 发行配置

使用现有正式签名流程，在发布机器配置自己的 HTTPS 地址：

```sh
./gradlew :app:assembleOnlineRelease \
  -Psensorlab.accountApiBase=https://accounts.example.org \
  -Psensorlab.updateManifestUrl=https://updates.example.org/online.json
```

上传正式签名 APK，随后更新清单。清单和 APK 地址必须直接返回 HTTPS 200；客户端不跟随重定向。示例清单结构：

```json
{
  "channel": "online",
  "versionCode": 9,
  "versionName": "1.6.1",
  "apkUrl": "https://updates.example.org/sensorlab-1.6.1-online.apk",
  "sha256": "替换为实际正式 APK 的 64 位 SHA-256"
}
```

用户从账号页检查、下载和安装更新。客户端检查渠道、版本、包名、SHA-256 和安装包签名，最终安装由 Android 系统确认。更新入口也可在未登录时使用，方便修复已失效客户端。离线构建仍不联网，因强制登录政策而只显示迁移提示，不应作新版功能发行包。

## 授权项

启动时可恢复登录凭据，但模块访问须取得服务器签发、通过内置公钥验签、与本账号和设备绑定且未过期的授权。展示用的授权摘要不会放行。应用运行时约每分钟重新校验一次，校验失败或过期时关闭模块入口。

| 授权项 | 功能 |
| --- | --- |
| `core` | 总览、基础传感器、相机、录制、记录、设备信息 |
| `gnss_ppk` | 定位模块和录制中的 GNSS 通道；录制同时需要 `core` |
| `ins_fusion` | 融合视图 |
| `calibration` | 相机标定 |
| `quality` | 质量分析和报告读取 |
| `reports` | ZIP 导出和局域网传输 |

服务器应在签名令牌中的 `features` 字段返回管理员批准的功能键，并提供 `sub`、`device_id` 和 `exp`。上线前分别验证无授权、部分授权、授权撤回、断网和令牌过期，一个缺少相应授权的账号应无法启动对应操作。
