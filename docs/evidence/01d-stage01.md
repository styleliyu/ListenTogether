# 01d 阶段 01 收口验收（双浏览器联调 + PostgreSQL 16 基准）

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。本记录补齐 [阶段 01](../EXECUTION.md#01-java-房间与播放协议) 所需的双浏览器实机联调与同 PostgreSQL 16 数据集单实例性能对比。所有验证均在本地隔离环境完成，未连接生产库，未推送或部署。

## 一、最小适配与回归

- [pom.xml](../../backend/pom.xml) 增加 `org.postgresql:postgresql`（runtime）；[schema.sql](../../backend/src/main/resources/schema.sql) 改为 `CREATE TABLE/INDEX IF NOT EXISTS` 幂等建表；[application.properties](../../backend/src/main/resources/application.properties) 开启 `spring.sql.init.mode=always` 与本地回环来源配置；[RoomEndpoint.java](../../backend/src/main/java/com/allcanlisten/room/RoomEndpoint.java) 补齐本地开发 CORS、WebSocket 来源白名单与本地直链 `/api/parse-text`（不发外网请求）。
- 回归结果：
  - `backend` `./mvnw.cmd -B -ntp clean verify`（PID `2628`）：`10/10` 通过，退出 `0`。
  - 01a（PID `37464`）、01b（PID `8976`）、01c（PID `20900`）Java 契约脚本全部退出 `0`。

## 二、双浏览器实机联调（原 React 前端 + 本地单实例 Java）

- **环境**：单实例 Java `rooms.jar`（`127.0.0.1:18080`，PID `31024`，H2 隔离库）+ 原 React 产物（`127.0.0.1:18081`，内存注入本地 API/WS 地址，不改磁盘文件）+ 本地回环测试 WAV 音频（`127.0.0.10:18082`）。使用 Playwright Chromium 两个隔离 `BrowserContext`（独立 `localStorage` 与 `x-pt-local-id`）交互真实页面。
- **实测路径与结果（0 条页面 `pageerror`）**：
  1. **临时房间**：房主在 `/create` 粘贴直链创建临时房（`/join` 设置昵称进入）→ 成员通过邀请链接入房，双方同步在线人数与入房通知 → 成员聊天实时同步到房主 → 房主 `shikwasa2` 播放器挂载并触发播控，通过队列“添加歌曲”弹窗追加 `track2.wav`，成员实时收到新队列项。
  2. **常驻房间**：房主创建常驻房 `双端联调常驻房` → 成员入房 → 房主在“管理”弹窗改名为 `联调已改名`（成员标题实时更新）→ 关闭全部 3 个成员权限开关（成员端“添加歌曲”按钮实时禁用）→ 核验安全边界：伪造 `x-pt-local-id` 调 HTTP 改名返回 `E4003`、伪造身份发 WS `FIRST_SEND` 直接关闭、受限真实成员发 WS `APPEND_QUEUE` 收到 `OPERATION_ERROR` → 房主在管理弹窗转让房主给成员（双方角色实时互换）→ 新房主点击“删除常驻房间”（双端收到删房状态，再次 `ENTER` 返回 `E4004`）。

## 三、PostgreSQL 16 单实例性能对比（Node vs Java）

- **脚本与复跑**：[bench-pg.mjs](../../benchmarks/rooms/bench-pg.mjs)，使用本机 `D:\Tools\PostgreSQL\bin` 在系统临时目录初始化隔离 PostgreSQL 16.14 实例（端口 `62818`，测毕 `pg_ctl stop -m fast` 并删除临时目录）。Node 与 Java 均配置连接池上限 `10`，每轮重置干净库、预置 20 个房间（每房 2 名成员）、预热 40 请求后，20 房并发各执行 15 轮（`HEARTBEAT` + `SET_ROOM_NAME`）共 **600 请求/轮**，交替运行 5 轮（共 6,000 请求）。

```powershell
& $node22 benchmarks/rooms/bench-pg.mjs
```

### 原始逐轮数据（可直接重算）

| 轮次 | 顺序 | 目标 | 请求数 | 错误数 | P50 (ms) | P95 (ms) | P99 (ms) | Max (ms) | 吞吐 (req/s) |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|
| 1 | 先 | Node | 600 | 0 | 13.41 | 17.66 | 72.16 | 76.58 | 1272.7 |
| 1 | 后 | Java | 600 | 0 | 7.77 | 12.89 | 14.46 | 16.88 | 2358.6 |
| 2 | 先 | Java | 600 | 0 | 7.28 | 11.72 | 13.73 | 15.78 | 2533.4 |
| 2 | 后 | Node | 600 | 0 | 13.65 | 16.64 | 17.76 | 18.99 | 1442.4 |
| 3 | 先 | Node | 600 | 0 | 13.70 | 17.59 | 18.82 | 19.83 | 1414.6 |
| 3 | 后 | Java | 600 | 0 | 5.98 | 9.81 | 11.15 | 12.14 | 3096.9 |
| 4 | 先 | Java | 600 | 0 | 6.13 | 9.53 | 11.66 | 12.48 | 3067.3 |
| 4 | 后 | Node | 600 | 0 | 13.37 | 16.71 | 17.75 | 18.15 | 1454.0 |
| 5 | 先 | Node | 600 | 0 | 13.96 | 17.17 | 18.38 | 21.78 | 1402.2 |
| 5 | 后 | Java | 600 | 0 | 5.69 | 9.99 | 11.93 | 15.22 | 3175.4 |

### 汇总与瓶颈说明

- **错误数**：`0 / 6000`（满足 0 错误门槛）。
- **Node 单实例**：HTTP P50 中位数 `13.65 ms`，HTTP P95 中位数 `17.17 ms`（范围 `16.64–17.66 ms`）。
- **Java 单实例**：HTTP P50 中位数 `6.13 ms`，HTTP P95 中位数 `9.99 ms`（范围 `9.53–12.89 ms`）。
- **P95 比值（Java / Node）**：`9.99 / 17.17 = 0.582`（远低于 `≤ 1.2` 门槛，吞吐提升约 2 倍）。
- **原因与瓶颈**：原 Node 在 PostgreSQL 上每次心跳/改名需读写整块 `rooms` + `legacy_data` JSONB 及成员集合，而 Java 按表拆行增量更新（`UPDATE room_members` / `UPDATE rooms SET name = ?`），大幅降低事务写放大与序列化开销；当前同机瓶颈主要在本地 PostgreSQL WAL 刷盘与 10 连接池竞争。

## 结论边界

- **阶段 01 验收通过**：单实例契约（01a/01b/01c）、原 React 双浏览器实机联调与同 PostgreSQL 16 基准均已取得实证。
- **尚未覆盖（属后续阶段）**：多音源授权与播放权隔离（阶段 02）、Redis 跨实例同步与故障恢复（阶段 03）、音乐 Agent（阶段 04）、推荐与 AI DJ（阶段 05/06）、线上容器化部署（阶段 07，且新服务器 ICP 备案尚未完成，暂不部署）。
