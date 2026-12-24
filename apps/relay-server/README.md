# AudioShare 自建公网中继服务 (`audioshare-relay-server`)

轻量 Rust WebSocket 中继服务，用于解决企业内网隔离/跨网收听场景：
- **零明文**：仅透传端到端加密（ChaCha20-Poly1305）的二进制音频帧。
- **1-to-N 省带宽扇出**：多台手机同时收听时，PC 仅上传 1 份 Opus 加密流（约 64~128 kbps）。
- **Access Key 防盗用**：通过 `AUDIOSHARE_ACCESS_KEY` 防止陌生人白嫖服务器带宽。
- **预留 P2P 信令面**：同一条 WSS 信道可直接透传未来的 ICE / QUIC 打洞信令。

## 1. 直接运行（开发/自测）

```bash
AUDIOSHARE_ACCESS_KEY="my-secret-key" ./audioshare-relay-server --bind 0.0.0.0:19001
```

健康检查：`curl http://127.0.0.1:19001/health`

## 2. 生产部署（推荐 Caddy 自动 HTTPS / WSS 443）

`Caddyfile` 示例（自动申请 Let's Encrypt 证书，443 端口穿透公司防火墙）：

```caddyfile
audio.yourdomain.com {
    reverse_proxy 127.0.0.1:19001
}
```

Nginx 反代示例：

```nginx
location /ws {
    proxy_pass http://127.0.0.1:19001;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_read_timeout 3600s;
}
```

## 3. PC 端与手机端接入参数

PC 端启动命令（同时开启局域网 + USB 自动隧道 + 公网中继）：
```powershell
.\audioshare-pc-cli.exe --relay wss://audio.yourdomain.com/ws --room OFFICE1 --relay-key my-secret-key
```
手机端填入中继地址 `wss://audio.yourdomain.com/ws`、房间号 `OFFICE1`、密钥 `my-secret-key`，选「自动选路」即可按 `USB → Wi-Fi → 公网中继` 自动连接。
