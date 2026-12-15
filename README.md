# 一起听 AllCanListen

一个适合个人自部署的实时同步听歌 Web 应用。创建房间后分享链接或二维码，就可以和朋友同步播放音乐、播客和本地音频。

本分支（`codex/portfolio-20261215`）为完整工程快照，包含 React 房间界面、Java 21 房间与授权服务、智能点歌、群体推荐、AI DJ 以及双库/双节点/双浏览器自动化验证（`main` 分支保留既有 Node.js 生产部署路径）。了解产品与架构请看[项目总指导](docs/PROJECT.md)、[本轮需求](docs/PRD.md)、[系统设计](docs/DESIGN.md)与[文档导航](docs/README.md)。

- 当前快照分支：[styleliyu/ListenTogether · codex/portfolio-20261215](https://github.com/styleliyu/ListenTogether/tree/codex/portfolio-20261215)
- 核心模块与验证：[Java 房间服务](backend/) · [React 房间界面](src/pages/RoomPage/) · [智能点歌与 AI DJ](backend/src/main/java/com/allcanlisten/agent/) · [群体推荐](backend/src/main/java/com/allcanlisten/recommend/) · [双浏览器验证](benchmarks/rooms/verify-06b-dual-browser.mjs) · [联合验收报告](docs/evidence/2026-12-15-06bc-joint-repair.md)
- 原项目：[yenche123/podcast-together](https://github.com/yenche123/podcast-together)

## 功能

- 创建临时房间或常驻房间，支持房间命名、删除和二维码分享。
- 房间内同步播放、暂停、进度、倍速、上一首、下一首和播放模式。
- 支持播放队列、点击切歌、删除歌曲、跳过当前、下一首播放。
- 支持房间内文字聊天，消息通过 WebSocket 在当前房间内广播。
- 支持房主权限控制、成员管理和房主转让。
- 支持播客链接、音乐平台单曲/歌单链接、音频直链解析。
- 支持本地音频上传，以及 `ncm`、`qmc`、`kgm`、`kwm` 等常见加密音乐文件解析。
- 支持大歌单渐进式导入、导入进度、取消导入和失败详情展示。
- 房间页采用控制台式布局，桌面端提供播放器/队列主区域和聊天/成员侧栏，移动端自动切换为单列。
- 房间页包含更清晰的当前播放高亮、导入状态卡片、聊天动态气泡、成员角色标识、分享和管理弹窗。

## 技术栈

- 前端：React + Vite + TypeScript。
- 状态管理：Zustand。
- 实时通信：原生 WebSocket。
- 后端：Node.js + Express + ws。
- 数据库：默认 SQLite，后端也支持可选 PostgreSQL provider。

当前默认仍使用 SQLite 保存房间与访客状态，运行时数据默认保存在 `server/data/`。如果配置 `DATABASE_PROVIDER=postgres`，后端会使用 PostgreSQL repository，并在空库启动时自动执行基础 schema 初始化。

房间聊天记录当前只以内存保存每个房间最近 50 条消息，服务重启后聊天历史会丢失。当前聊天室允许房间内成员发送文字消息，并带有基础防刷屏限制；后续可扩展聊天权限开关。

PostgreSQL 支持是可选 provider，不代表生产环境已经切换。当前 SQLite 源库如果没有需要保留的数据，可以直接使用空 PostgreSQL 数据库启动；如果未来需要迁移旧 SQLite 数据，仍建议先运行 dry-run 检查脚本。迁移说明见 [docs/postgres-migration.md](./docs/postgres-migration.md)。后端提供只读 dry-run 检查脚本：

```bash
cd server
npm run db:pg-dry-run
```

该脚本只读取 SQLite 并输出转换检查报告，不会写入 SQLite 或 PostgreSQL。

## 本地开发

建议使用 Node.js 18 LTS。

前端：

```bash
pnpm install
pnpm dev
```

后端：

```bash
cd server
npm install
npm run dev
```

前端根目录创建 `.env.local`：

```env
VITE_API_URL=http://127.0.0.1:3001/api
VITE_WEBSOCKET_URL=ws://127.0.0.1:3001/ws
VITE_HEARTBEAT_PERIOD=15
```

后端复制 `server/.env.example` 为 `server/.env`，按需修改：

```env
HOST=127.0.0.1
PORT=3001
DATABASE_PROVIDER=sqlite
SQLITE_DB_PATH=./data/podcast-together.db
CORS_ORIGIN=http://127.0.0.1:5173
UPLOAD_DIR=./data/uploads
```

PostgreSQL 可选配置示例：

```env
DATABASE_PROVIDER=postgres
DATABASE_URL=postgresql://user:password@localhost:5432/allcanlisten
PG_POOL_MAX=10
PG_IDLE_TIMEOUT_MS=30000
PG_CONNECTION_TIMEOUT_MS=5000
```

不要提交真实数据库密码。`DATABASE_URL` 只在 `DATABASE_PROVIDER=postgres` 时必需。

QQ 音乐 Cookie 和喜马拉雅开放平台密钥只应放在服务端环境变量或运行时文件里，不要提交到仓库。

## 构建与部署

前端：

```bash
pnpm build
```

后端：

```bash
cd server
npm run build
npm start
```

当前生产部署使用 GitHub Actions + GHCR + Docker Compose，并保留宿主机 Nginx 管理 HTTPS。完整流程见 [docs/docker-deployment.md](./docs/docker-deployment.md)；旧 PM2 流程保留在 [DEPLOY_SERVER.md](./DEPLOY_SERVER.md) 供回滚参考。

房间页 UI 调整只涉及前端展示和交互层，不需要变更数据库 schema，也不需要变更 WebSocket 消息协议。

## 不要提交

- `.env`
- `.env.local`
- `server/.env`
- QQ 音乐 Cookie
- `server/data/`
- `node_modules/`
- `dist/`
- `server/dist/`
- 本地部署压缩包，例如 `deploy-packages/`

## 许可

MIT
