<p align="center">
  <img src="public/favicon.svg" alt="一起听 AllCanListen 图标" width="84" height="84" />
</p>

<h1 align="center">一起听 · AllCanListen</h1>

<p align="center">
  免注册的实时同步听歌与播客 Web 应用——创建房间分享链接或二维码，和朋友听在同一个进度里。
</p>

<p align="center">
  <a href="https://podcast.still-fantasy.com/">在线体验</a>
  ·
  <a href="https://github.com/styleliyu/ListenTogether">GitHub 仓库</a>
  ·
  <a href="docs/docker-deployment.md">Docker 部署文档</a>
</p>

---

## 核心功能

- **免注册开房与协作**：支持临时房间与常驻房间、房间命名、链接/二维码邀请、实时在线成员列表、房主转让，以及细粒度权限控制（播放控制、队列管理、歌单导入独立开关）。
- **低延迟实时同步**：基于 WebSocket 同步播放、暂停、进度拖动、倍速、上一首/下一首、顺序/随机/单曲循环，以及队列点歌、删除、跳过、设为下一首与房间文字聊天。
- **链接与分享文案一键导入**：支持直接粘贴 App 分享文案（自动提取链接并展开短链），兼容主流播客、RSS 源、音乐单曲/歌单与音频直链。
- **本地普通与加密音频**：支持上传 `mp3`、`m4a`、`aac`、`flac`、`wav`、`ogg` 等本地音频，内置浏览器端解密以尝试导入 `ncm`、`qmc`、`kgm`、`kwm` 等常见加密音乐文件。
- **大歌单渐进式导入**：先解析首批可播曲目快速建房开播，其余歌曲后台逐首入队，实时展示解析/成功/失败统计与失败原因，支持随时取消。
- **响应式界面与 PWA**：桌面端提供播放器/队列主区与聊天/成员侧栏，移动端自动切为单列，支持浅色/深色主题与 PWA 安装。

---

## 支持音源与边界说明

| 来源类型 | 支持范围 | 说明 |
| --- | --- | --- |
| **网易云音乐** | 公开单曲、公开歌单（自动补全列表，最多 200 首）、播客/电台声音（`program` / `dj`）、移动端与短链（`163cn.tv` 等） | 仅解析平台公开可播资源；VIP 或版权受限曲目无法在无授权状态下获取完整音频，页面会明确提示原因，可更换公开曲目、播客或使用本地上传 |
| **主流播客** | 小宇宙（单集、节目主页多集队列、`xyzfm.link` 短链）、Apple Podcast（单集与节目队列）、标准 RSS / Atom XML 源、微信公众号音频、`pod.link` 等 | 节目页与 RSS 源可直接生成多集播放队列；喜马拉雅需服务端自行配置官方开放平台密钥 |
| **其他音乐平台** | QQ 音乐、酷狗、酷我、千千/百度单曲与歌单 | 受第三方接口策略与地区版权影响，部分曲目可能需要对应运行时配置或无法解析 |
| **直链音频** | `.mp3`、`.m4a`、`.aac`、`.wav`、`.ogg`、`.flac`、`.opus` | 校验公网地址后供房间内成员同步播放 |
| **本地上传** | 常见音频格式及 `ncm`/`qmc`/`kgm`/`kwm` 本地解密上传 | 支持 `Range` 分片拖动播放；默认单文件上限 `100 MB`、单次最多 `30` 个文件（可配置） |

---

## 技术栈与设计

### 技术栈

- **前端**：React 18 + Vite + TypeScript + Zustand + Shikwasa + Vite PWA
- **后端**：Node.js + Express + `ws` + TypeScript
- **数据存储**：支持 SQLite（默认）与 PostgreSQL
- **容器化部署**：Docker Compose + Nginx + GitHub Actions

### 架构与安全设计

- **同房串行写入**：按 `roomId` 串行执行状态更新与落库，避免并发心跳、进出房与队列修改互相覆盖；外部音频链接解析在锁外执行，不阻塞房间内其它操作。
- **身份绑定与最小权限**：WebSocket 连接首包绑定 `roomId + clientId`，校验 `Origin` 与房间状态（已删/过期房间拒绝写入）；队列管理与歌单导入权限独立校验；后台歌单导入逐首复核发起人在房状态与权限。
- **防乱序播放同步**：服务端统一以服务器时钟记账并拦截负数进度；通过播放轮次 `playEpoch` 与条目 ID 校验，防止多端曲终并发双切或旧曲目迟到事件污染新曲目。
- **广播分桶与慢连接保护**：WebSocket 按房间分桶广播，发送缓冲区超过 `2 MiB` 的慢连接自动断开，避免单端弱网拖垮同房连接。
- **解析与上传防护**：外链抓取与重定向全程校验公网目标地址（拦截回环、内网私有网段与云元数据 IP）并限流；音频上传限制单文件大小与单次数量。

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

常用环境变量（`server/.env`）：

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

使用 PostgreSQL 时配置：

```env
DATABASE_PROVIDER=postgres
DATABASE_URL=postgresql://user:password@localhost:5432/allcanlisten
PG_POOL_MAX=10
PG_IDLE_TIMEOUT_MS=30000
PG_CONNECTION_TIMEOUT_MS=5000
```

> 请勿提交 `.env`、`server/.env`、数据库密码、QQ 音乐 Cookie 或喜马拉雅开放平台密钥。SQLite 迁往 PostgreSQL 前可运行只读检查：`cd server && npm run db:pg-dry-run`（见 [docs/postgres-migration.md](docs/postgres-migration.md)）。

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

### 3. 构建与测试

```bash
# 前端类型检查与构建
pnpm build

# 后端编译与单元测试
cd server
npm run build
npm run test:prod-hardening
```

---

## 部署

支持通过 Docker Compose 与宿主机 Nginx 部署（详见 [docs/docker-deployment.md](docs/docker-deployment.md)；旧 PM2 方式保留于 [DEPLOY_SERVER.md](DEPLOY_SERVER.md) 供参考）。

---

## 说明与许可

- 本项目仅供个人自部署与朋友间合规音频同步收听，不提供绕过任何平台会员付费或版权保护的能力。
- 房间聊天记录默认保存在进程内存（每房最近 50 条），服务重启后会清空。
- 灵感来源：[yenche123/podcast-together](https://github.com/yenche123/podcast-together)
- 开源许可：MIT（见 [LICENSE](LICENSE)）
