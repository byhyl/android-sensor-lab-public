# SensorLab Platform

从本目录运行 PC 客户端及 FastAPI 服务。请为本地开发使用独立的 Python 环境，依赖见各子目录。生产地址已替换为示例域名，打包前请配置自有服务。签名私钥、管理凭据和数据库不得提交。

```powershell
cd server
python -m uvicorn app.main:app --host 127.0.0.1 --port 8000
# 在 platform 目录另开终端
python -m pc.main
```

[服务接口](docs/API.md) · [数据格式](shared/DATA_CONTRACTS.md) · [局域网协议](shared/LAN_PROTOCOL.md)

旧版授权迁移需要在服务端配置环境变量 `SENSORLAB_RSTAO_PUBLIC_KEY`。未配置时拒绝旧版授权验签。
