# 06 AI DJ 与多人队列

本任务严格遵循 [R6 AI DJ](../PRD.md#r6-ai-dj)、[D6 自动续歌](../DESIGN.md#d6-自动续歌) 与 [阶段 06 验收计划](../EXECUTION.md#06-ai-dj-与多人队列)，将阶段 03（有序事件与跨实例同步）、阶段 04（房间唯一写边界）和阶段 05（群体推荐、共同可播与投票）整合为完整的 **AI DJ 自动队尾续歌闭环**，并在原 React 队列区补齐 DJ 开关/状态条与下一首投票入口。

## 架构与并发防重边界

1. **房间 DJ 状态与代次（`rooms` + `dj_refill_tasks`）**：
   - `rooms` 新增 `dj_enabled`、`dj_generation`、`member_version`、`dj_status`、`dj_status_message`、`dj_target_buffer`。
   - 新成员加入或成员离房递增 `member_version`；房主开关 DJ、房主转让或删房均递增 `dj_generation`（房主转让/删房自动关闭 DJ），使所有旧代次在途任务立即失效。
   - `dj_refill_tasks` 以 **`(room_id, dj_generation, slot)` 为唯一主键**，配合 `lease_expires_at` 租约，保证多实例同时发现队列不足时跨实例只领取并补队一次。
2. **锁外选歌 + 锁内六重核验（`RoomAgentGateway`）**：
   - 耗时的群体推荐/模型调用全程在事务外执行，不阻塞手动切歌与播控。
   - 写入阶段进入房间行锁事务，一次性核验：(1) `state=OK` 与 `dj_enabled=TRUE`；(2) `dj_generation` 未变；(3) `queue_version` 未变且剩余待播仍低于缓冲阈值（期间发生人工插歌或队列补满则丢弃旧结果）；(4) `member_version` 未变；(5) 成员偏好画像版本签名未变；(6) 成员音源授权签名未变且目标录音仍为全员共同可播。
   - 严格只允许 **队尾追加**，禁止删除、重排人工点歌或抢切当前曲目；成功提交后原子追加 `NEW_STATUS` + `ROOM_NOTICE` 到 `room_events` 复用阶段 03 跨实例广播，并补记多轮公平性曝光。
3. **容错与可控延迟测试入口（`AiDjService` / `AiDjEndpoint`）**：
   - 无共同可播曲目或模型/选歌不可用时，DJ 置为 `PAUSED_NO_CANDIDATE` / `PAUSED_MODEL_UNAVAILABLE` 并通知房间，保留原队列与所有手动控制。
   - 提供 `GET /api/dj/rooms/{roomId}`、`POST /api/dj/rooms/{roomId}/toggle`（仅房主）与 `POST /api/dj/rooms/{roomId}/tick`（支持测试注入 `simulateDelayMs` 与 `simulateModelUnavailable`）。
4. **React 队列区轻量集成（`src/`）**：
   - 在现有 [QueueList.tsx](../../src/components/room/QueueList.tsx) 与 [RoomPage.tsx](../../src/pages/RoomPage/RoomPage.tsx) 中嵌入 AI DJ 状态/开关条与下一首群体推荐/投票卡片，保留原播放器布局。

## 验收标准

- Java 集成单测 `AiDjServiceTest` 覆盖房主权限、双实例租约竞争只补队一次、6 类在途变更（人工插歌、关闭 DJ、成员离房、偏好变化、授权过期、房主转让）全部丢弃旧候选不覆盖人工点歌，以及无共同可播/模型故障降级保留手动切歌。
- `evals/dj/run-eval.mjs` 验证双进程共享数据库跨实例防重、可控延迟竞态回放、断模型手动切歌，以及交替 5 轮 **关闭 DJ vs 开启 DJ** 的手动切歌 P95 对照（增幅 `≤ 20%`、0 人工点歌丢失）。
- 保持阶段 01~05 全量单测与回归通过；暂不更新 `docs/INTERVIEW.md`，仅本地开发验证。
