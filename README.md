<p align="center">
  <img src="public/favicon.svg" alt="一起听 AllCanListen 图标" width="84" height="84" />
</p>

<h1 align="center">一起听 · AllCanListen</h1>

<p align="center">
  免注册的实时同步听歌与播客 Web 应用——创建房间分享链接或二维码，和朋友听在同一个进度里。
</p>

<p align="center">
  <a href="https://podcast.still-fantasy.com/">线上体验（已备案）</a>
  ·
  <a href="https://github.com/styleliyu/ListenTogether">GitHub 仓库</a>
  ·
  <a href="docs/docker-deployment.md">Docker 部署文档</a>
</p>

---

## 核心功能（线上运行版本）

- **免注册开房与协作**：支持临时房间与常驻房间、房间命名、链接/二维码邀请、实时在线成员列表、房主转让以及细粒度权限开关（播放控制、队列管理、歌单导入独立控制）。
- **低延迟实时同步**：基于 WebSocket 同步播放、暂停、进度拖动、倍速、上一首/下一首、顺序/随机/单曲循环，以及队列点歌、删除、跳过、设为下一首与房间文字聊天。
- **链接与分享文案一键导入**：支持直接粘贴 App 分享的完整中文文案（自动提取 URL 并展开短链），涵盖音乐单曲/歌单、主流播客单集/节目页、标准 RSS 源和直链音频。
- **本地普通与加密音频**：支持上传 `mp3`、`m4a`、`aac`、`flac`、`wav`、`ogg` 等本地音频，并内置浏览器端解密以尝试导入 `ncm`、`qmc`、`kgm`、`kwm` 等常见加密音乐文件。
- **大歌单渐进式导入**：先解析首批可播曲目快速建房开播，其余歌曲后台逐首入队，实时展示已解析/已加入/失败统计与失败原因，支持随时取消。
- **响应式 Quiet Studio 界面**：桌面端采用播放器/队列主区 + 聊天/成员侧栏布局，移动端自动切为单列，支持浅色/深色主题与 PWA 安装。

---

## 支持音源与边界说明

| 来源类型 | 支持范围 | 说明与边界 |
| --- | --- | --- |
| **网易云音乐** | 公开免费单曲、公开歌单（自动补全列表，最多 200 首）、**播客/电台声音（`program` / `dj`）**、移动端与短链（`163cn.tv` 等） | 仅解析平台公开可播资源；**VIP 或版权受限曲目无法在无授权状态下获取整曲**，页面会明确提示受限原因，建议更换公开曲目、播客或本地上传 |
| **主流播客** | **小宇宙**（单集、节目主页多集队列、`xyzfm.link` 短链）、**Apple Podcast**（单集与节目队列）、**标准 RSS / Atom XML 源**、微信公众号音频、`pod.link` 等 | 小宇宙/Apple Podcast/RSS 节目源可直接生成多集播放队列；喜马拉雅需服务端自行配置官方开放平台密钥 |
| **其他音乐平台** | QQ 音乐、酷狗、酷我、千千/百度单曲与歌单 | 受第三方接口策略与地区版权影响，部分曲目可能需要对应运行时配置或无法解析 |
| **直链音频** | `.mp3`、`.m4a`、`.aac`、`.wav`、`.ogg`、`.flac`、`.opus` | 直接校验公网地址后供房间内成员同步播放 |
| **本地上传** | 常见音频格式及 `ncm`/`qmc`/`kgm`/`kwm` 本地解密上传 | 支持 `Range` 分片拖动播放；默认单文件上限 `100 MB`、单次最多 `30` 个文件（可通过环境变量调整） |

---

## 架构与工程实践

### 生产技术栈（当前 `main` 分支）

- **前端**：React 18 + Vite + TypeScript + Zustand + Shikwasa + Vite PWA
- **后端**：Node.js + Express + `ws` + TypeScript
- **数据存储**：生产环境使用 PostgreSQL（本地开发默认支持 SQLite，可选切换 PostgreSQL）
- **部署交付**：GitHub Actions + GHCR + Docker Compose + 宿主机 Nginx HTTPS 反代

### 已落地的稳定性与安全加固

- **同房并发串行化**：按 `roomId` 串行执行状态修改与落库，避免并发心跳、进出房与改队列互相覆盖；外部音源网络请求在锁外执行，不阻塞同房其它操作。
- **身份绑定与最小权限**：WebSocket 连接首包绑定 `roomId + clientId`，拒绝跨房或改包冒充；校验 `Origin` 与房间状态（已删/过期房间拒绝写入）；队列写入与歌单导入权限独立生效；后台歌单导入每首入队前复核发起人在房状态与权限。
- **防乱序播放同步**：播放操作统一以服务端时钟记账并拦截负数进度；引入播放轮次 `playEpoch` 与条目 ID 校验，防止多端曲终并发触发双切或旧曲目迟到事件污染新曲目；删空队列同步清空残留内容。
- **广播分桶与慢连接保护**：WebSocket 按房间分桶索引广播，发送缓冲区超 `2 MiB` 的慢连接自动断开，避免单端弱网拖垮同房或撑高内存。
- **公网解析与上传边界**：外链抓取与重定向全程做 SSRF 校验（拦截回环、内网私有网段与云元数据地址）及 IP/全局限流；音频上传限制单文件大小与单次文件数。

---

## 版本演进说明：线上轻量版 vs 线下高并发演进版

本项目并不是两个孤立仓库，而是**同源共用、按运行资源与使用场景裁剪的同一产品**：前端播放器、视觉资产、基础外链/本地音频能力与核心房间协议共享演进，高价值的并发与安全修复双向复用；线上公网版仅裁掉**当前线上非必要功能**及 **2C4G 单机承载不了的重型中间件**。

| 维度 | 线上公开版（本分支 `main`） | 线下高并发与 AI 演进线（独立工程分支） |
| --- | --- | --- |
| **运行定位** | 2C4G 腾讯云已备案公网服务，面向真实用户开箱即用 | 16C16G 隔离环境下的 Java 分布式高并发架构演进与容量压测 |
| **后端技术栈** | Node.js + Express + `ws` + PostgreSQL | Java 21 + Spring Boot 4 + Spring Cloud Gateway / Nacos / OpenFeign / Resilience4j + Redis + Kafka Outbox/DLQ + Prometheus / Grafana |
| **共用能力** | React 前端、视觉图标、链接/播客/本地解密上传、房间与权限契约、并发锁/身份绑定/`playEpoch`/慢连接与安全加固 | 复用同源前端与房间核心契约，并将实测发现的并发、安全与同步修复反哺线上 |
| **按需裁剪** | **不启用 AI 助手/AI DJ，不部署重型分布式中间件** | 承载多级缓存与心跳卸压、Kafka 异步削峰、微服务容错、k6 容量压测（实测开环 `3,000 req/s` 零丢包、`1,000` 持久 WS 连接 100% 精确送达与收敛）及可选 AI 能力 |

---

## 本地开发

建议使用 Node.js 20/22 LTS 与 pnpm 8。

### 1. 启动后端

```bash
cd server
npm install
cp .env.example .env
npm run dev
```

后端常用环境变量（`server/.env`）：

```env
HOST=127.0.0.1
PORT=3001
DATABASE_PROVIDER=sqlite
SQLITE_DB_PATH=./data/podcast-together.db
CORS_ORIGIN=http://127.0.0.1:5173
UPLOAD_DIR=./data/uploads
UPLOAD_MAX_FILE_MB=100
UPLOAD_MAX_FILES=30
```

如需连接 PostgreSQL：

```env
DATABASE_PROVIDER=postgres
DATABASE_URL=postgresql://user:password@localhost:5432/allcanlisten
PG_POOL_MAX=10
PG_IDLE_TIMEOUT_MS=30000
PG_CONNECTION_TIMEOUT_MS=5000
```

> 切勿提交 `.env`、`server/.env`、数据库密码、QQ 音乐 Cookie 或喜马拉雅开放平台密钥。SQLite 向 PostgreSQL 迁移前可运行只读检查：`cd server && npm run db:pg-dry-run`（详见 [docs/postgres-migration.md](docs/postgres-migration.md)）。

### 2. 启动前端

在项目根目录创建 `.env.local`：

```env
VITE_API_URL=http://127.0.0.1:3001/api
VITE_WEBSOCKET_URL=ws://127.0.0.1:3001/ws
VITE_HEARTBEAT_PERIOD=15
```

安装并启动：

```bash
pnpm install
pnpm dev
```

### 3. 测试与生产构建

```bash
# 前端类型检查与构建
pnpm build

# 后端构建与解析/安全加固单元测试
cd server
npm run build
npm run test:prod-hardening
```

---

## 生产部署

生产环境采用 GitHub Actions + GHCR + Docker Compose，宿主机 Nginx 负责域名与 HTTPS 终结（完整步骤见 [docs/docker-deployment.md](docs/docker-deployment.md)，旧 PM2 方式保留于 [DEPLOY_SERVER.md](DEPLOY_SERVER.md) 供参考）。

---

## 合规与使用边界

- 本项目仅供个人自部署学习与朋友间合规音频同步收听，不提供绕过任何平台会员付费或 DRM 版权保护的能力。
- 聊天记录默认保留在进程内存（每房最近 50 条），服务重启后会清空。

## 致谢与许可

- 原项目灵感来源：[yenche123/podcast-together](https://github.com/yenche123/podcast-together)
- 开源许可：MIT（见 [LICENSE](LICENSE)）
