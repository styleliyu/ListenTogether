# 06 AI DJ 与多人队列验收

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。本记录对应 [06 AI DJ 计划](../plans/06-ai-dj.md) 与 [阶段 06 验收计划](../EXECUTION.md#06-ai-dj-与多人队列)。所有验证在本地隔离环境（隔离 PostgreSQL 16.14 + 本地 H2）完成，未连接生产库，未提交、推送或部署。

## 复跑

```powershell
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
Push-Location backend
try {
    .\mvnw.cmd -B -ntp clean verify
    if ($LASTEXITCODE -ne 0) { throw 'Java build failed' }
} finally {
    Pop-Location
}
node evals/dj/run-eval.mjs
```

## 架构集成清单

- **数据层与房间边界（[schema.sql](../../backend/src/main/resources/schema.sql)、[RoomModels.java](../../backend/src/main/java/com/allcanlisten/room/RoomModels.java)、[RoomService.java](../../backend/src/main/java/com/allcanlisten/room/RoomService.java)）**：
  - `rooms` 新增 `dj_enabled`、`dj_generation`、`member_version`、`dj_status`、`dj_status_message`、`dj_target_buffer`；成员入房/离房递增 `member_version`，房主转让/离房换主/删房立即停用 DJ 并递增 `dj_generation`，废弃全部旧代次在途任务。
  - 新增 `dj_refill_tasks`，以 `(room_id, dj_generation, slot)`（`slot = queue_version`）为主键配合 `lease_expires_at` 租约，保证多实例同时巡检时跨实例只领取并补队一次。
- **锁外选歌 + 锁内六重核验（[RoomAgentGateway.java](../../backend/src/main/java/com/allcanlisten/room/RoomAgentGateway.java)、[AiDjService.java](../../backend/src/main/java/com/allcanlisten/agent/AiDjService.java)、[AiDjEndpoint.java](../../backend/src/main/java/com/allcanlisten/agent/AiDjEndpoint.java)）**：
  - 耗时推荐/模型调用全程在锁外执行；入队前进入短事务锁定房间行，依次复核 `state=OK && dj_enabled`、`dj_generation`、任务租约、`queue_version` 与缓冲余量、`member_version`、成员画像版本签名与实时音源授权签名（含 `expires_at > now`）。
  - 严格仅允许 **队尾追加**，不删除/重排人工点歌、不抢切当前曲目；成功后才记录多轮公平性曝光，避免废弃候选污染历史。
  - 配套修正：放宽 [RoomMediaService.java](../../backend/src/main/java/com/allcanlisten/room/RoomMediaService.java#L299-L303) 切歌校验，允许切到不带公共 `audioUrl` 但有 `recordingId` 的受控录音（延续阶段 02 隐私隔离）；[CatalogEndpoint.java](../../backend/src/main/java/com/allcanlisten/catalog/CatalogEndpoint.java#L183-L197) 补齐本人授权接口 `POST /api/catalog/grants/{provider}`；[RoomEndpoint.java](../../backend/src/main/java/com/allcanlisten/room/RoomEndpoint.java#L43) CORS 补齐 `PUT, DELETE`。
- **React 队列区集成（`src/`）**：新增 [djRecommendRequest.ts](../../src/services/djRecommendRequest.ts) 与 [DjRecommendBar.tsx](../../src/components/room/DjRecommendBar.tsx)，嵌入 [QueueList.tsx](../../src/components/room/QueueList.tsx) 与 [roomPage.css](../../src/pages/RoomPage/roomPage.css)，持续展示 AI DJ 状态、房主一键开关/关闭入口及下一首群体推荐投票（仅房间汇总理由，保留原有播放器布局）。

## 一、Java 集成单测与全量回归

- `backend` `./mvnw.cmd -B -ntp clean verify`（PID `32300`）：**37/37 通过**（Agent 5 + **AiDj 6** + Catalog 5 + Recommendation 6 + PlaylistImport 3 + RoomEventSync 2 + Room 10）。
- [AiDjServiceTest.java](../../backend/src/test/java/com/allcanlisten/agent/AiDjServiceTest.java) 6 项测试覆盖：非房主开关拒绝 `403` 与队尾追加保护人工曲目、并发租约竞争仅补队 1 次、人工插歌 `QUEUE_CHANGED` 丢弃旧结果、关闭 DJ 与房主转让零残留任务、成员离房 `MEMBERS_CHANGED` / 偏好变更 `PREFERENCES_CHANGED` / 授权过期 `GRANTS_CHANGED` 全部拦截过时候选，以及模型故障与无共同候选暂停降级不阻断手动控制。
- 前置阶段回归（全部退出 `0`，临时数据与进程已清空）：01a（PID `21912`）、01b（PID `27248`）、01c（PID `20812`）、02a（PID `33652`）、04 音乐 Agent（PID `5104`，8/8 通过，预览 P95 `12 ms`）、05 群体推荐（PID `17684`，热缓存 P95 `4.37 ms`）。

## 二、真实 PostgreSQL 16 双实例、可控延迟竞态与手动切歌 P95 对照

- **环境**：隔离 PostgreSQL 16.14（`127.0.0.1:37635`）+ 双 Java 实例 `dj-node-A`（PID `13344`，端口 `37654`）与 `dj-node-B`（PID `19948`，端口 `37670`）+ 基准实例 `dj-bench`（真实 `@Scheduled` 后台 DJ 巡检开启，`pollMs=300`）。
- **功能与并发不变量验证（全部通过）**：
  - 跨实例租约竞争：A/B 同时触发补歌，**仅 1 个实例入队**（`dualInstanceLeaseSingleAppend=true`），连在 B 的远端 WebSocket 成员实时同步看到队尾新增曲目；
  - 可控延迟在途竞态全部命中并丢弃旧候选：`QUEUE_CHANGED`（人工 WS 插歌不被覆盖）、`MEMBERS_CHANGED`（成员离房）、`PREFERENCES_CHANGED`（偏好变更）、`GRANTS_CHANGED`（成员平台授权过期）、`OWNER_TRANSFER_DISABLE`（房主转让自动关闭 DJ 且旧结果丢弃）、`PAUSED_MODEL_UNAVAILABLE_MANUAL_SKIP_OK`（模拟断模型后 DJ 暂停，房主手动 `QUEUE_SKIP_CURRENT` 正常切歌并同步双端）。

### 手动切歌 P95 对照（关闭 DJ vs 开启 DJ，交替 5 轮 × 20 次/模式，共 200 次手动切歌）

| 轮次 | 顺序 | 关闭 DJ P50 / P95 / Max (ms) | 开启 DJ P50 / P95 / Max (ms) | 人工点歌丢失 |
|---|---|---:|---:|---:|
| 1 | 先关后开 | `15.58 / 16.09 / 31.53` | `15.70 / 16.07 / 16.07` | `0` |
| 2 | 先开后关 | `15.55 / 16.30 / 16.31` | `15.53 / 16.06 / 16.22` | `0` |
| 3 | 先关后开 | `15.48 / 16.26 / 16.27` | `15.49 / 16.31 / 25.01` | `0` |
| 4 | 先开后关 | `15.46 / 16.03 / 16.38` | `15.24 / 16.27 / 23.09` | `0` |
| 5 | 先关后开 | `15.05 / 15.96 / 16.02` | `15.50 / 16.13 / 30.98` | `0` |

- **汇总**：关闭 DJ 手动切歌 P95 中位数 **`16.09 ms`**（范围 `15.96–16.30 ms`）；开启 DJ（后台 `@Scheduled` 活跃巡检）手动切歌 P95 中位数 **`16.13 ms`**（范围 `16.06–16.31 ms`）；**P95 比值 `1.002`（增幅仅 `+0.2%`，远低于 `≤ 20%` 门槛），人工点歌丢失数 `0`**。

## 结论边界

- **已验证（本地隔离）**：双实例共享 PostgreSQL 16 跨实例只补队一次、6 类在途变更拦截、模型故障暂停保留手动切歌，以及开启 DJ 对手动切歌 P95 近零影响（`1.002×`）均已实证。
- **延后至阶段 07 统一验证**：本机根目录 `node_modules` 暂未安装，前端新组件（04 聊天区 Agent + 06 队列区 DJ/投票）的 `vite build` 与桌面/手机双浏览器端到端最小演示留待阶段 07 部署演练一并执行；`docs/INTERVIEW.md` 按用户要求延后统一整理。
