# OpsPilot 公网上线部署指南（BYOK 安全模式）

OpsPilot 内置 `public` 安全部署 Profile，**无需服务器自备大模型 API Key**：访客打开网页后在「模型配置 (BYOK)」中填写自己的 **DeepSeek / 通义千问 / OpenAI** 等兼容接口 Key 即可直接使用。

## 安全模型（为什么可以放心公网部署）
1. **密钥零落库**：访客填入的 `API Key` 仅保存在其浏览器 `localStorage`，随 `POST /api/runs` 请求头（`X-LLM-Api-Key`）单次透传至内存，任务结束/失败立即清除，**绝不写入数据库、Checkpoint、Redis 或日志**。
2. **SSRF 防护**：`public` 模式下 `DynamicByokLlmClient` 会拦截 `localhost`、`127.*`、`10.*`、`172.16-31.*`、`192.168.*`、`169.254.*` 等内网与云元数据地址。
3. **禁用故障注入**：`public` 模式下 `POST /api/chaos/*` 自动返回 `403 Forbidden`，避免访客操作宿主机数据库/Redis。
4. **低成本单容器**：默认使用 H2 内存库 + 内存事件流，**1 个容器（512MB 内存）**即可上线体验；也可按需接入外部 PostgreSQL (`pgvector`) 和 Redis。

## 方式一：Railway / Render / Fly.io 一键容器部署（推荐，最快）
1. 直接关联你的 GitHub 仓库：`https://github.com/chisa666/opspilot`
2. 平台自动识别根目录 [Dockerfile](./Dockerfile)
3. 保持默认环境变量：`SPRING_PROFILES_ACTIVE=public`、`PORT=8080`
4. 部署完成后把生成的域名放进你的简历链接即可！

## 方式二：云服务器（阿里云 ECS / 腾讯云轻量）Docker 部署
```bash
git clone https://github.com/chisa666/opspilot.git
cd opspilot
docker build -t opspilot:latest .
docker run -d --name opspilot -p 8080:8080 \
  -e SPRING_PROFILES_ACTIVE=public \
  --restart unless-stopped opspilot:latest
```

### Nginx 反向代理（必须关闭 SSE 缓冲！）
```nginx
location / {
    proxy_pass http://127.0.0.1:8080;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_buffering off;
    proxy_cache off;
    proxy_read_timeout 3600s;
    chunked_transfer_encoding on;
}
```
