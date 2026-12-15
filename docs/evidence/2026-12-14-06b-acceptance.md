# 06b 房间一致性与个人播放修复独立验收报告

2026-12-15 · Windows x64 · 分支 `main` · `HEAD 7ed9ba3` 加未提交工作区 · JDK 21 · PostgreSQL 16.14 · Node 26.14.0 · pnpm 8.15.9 · Chromium 1223（headless）

依据：[06b 修复方案](../plans/06b-consistency-and-playback.md)、[架构与完成度审核](2026-12-14-architecture-audit.md)、[25 项基线结果](2026-12-14-audit-results.json)、[PRD](../PRD.md)、[DESIGN](../DESIGN.md) 与 [EXECUTION](../EXECUTION.md)。

> **总结论**：06b 方案全部 7 个步骤已按 Red-Green-Refactor 顺序实施并通过双库（H2 + 真实 PostgreSQL 16.14）、双实例并发、全量回归及双浏览器真实 React 播放验收。原 `RoomConsistencyAuditIT` 源码**零修改**（SHA-256 `4D21EAE57CFBF43DCA428080F817D0395177CD99A2E826022A923A81EB2747FB` 与基线逐字节一致），在 H2 与 PostgreSQL 16.14 上均由修复前 **4/25 通过、21 失败** 提升至 **22/25 通过、3 失败**（退出码 `1`，仅余方案明确暂缓的 3 项）；原有 37 项 Java 测试加上本轮新增的 10 项反例回归测试共计 **47/47 通过**；01a、01b、01c-epoch、02a、02b、03、04、05、06、播放探针、隔离 React 构建与双浏览器真实播放全部通过，四项性能门槛全部达标。本轮仅限本地隔离验证，**未提交、未推送、未部署、未连生产库或付费外部服务**。

---

## 一、问题根因与修复方案

### 1.1 重点反例复盘：Agent 读后写窗口覆盖人工点歌

- **复现现象**：队列 `[a, b]`，Agent 查完 `queue_version=1` 后暂停；并发人工 `APPEND_QUEUE` 成功提交 `manual` 并推进 `event_seq`；恢复 Agent 后，Agent 先执行整队 `DELETE + INSERT` 覆盖 `[a, b, ai]`，随后写 `room_events` 命中主键冲突抛出 `DuplicateKeyException`，但数据库最终残留 `[a, b, ai]`，已确认的人工歌曲 `manual` 消失。
- **根因链条**：
  1. `RoomAgentGateway` 公开入口直接调用同类 `@Transactional` 方法（Spring AOP 自调用绕过代理），导致每条 SQL 独立自动提交，`SELECT ... FOR UPDATE` 行锁在下一条语句前立即释放，异常无法回滚。
  2. `RoomService.replaceQueueItems` 采用整表 `DELETE FROM room_queue_items` + 全量重插，扩大了非原子覆盖的破坏面。
  3. 通知分发耦合在事务逻辑附近，且 `PlaylistImportService` 的批次与取消未写入 `room_events` 发件箱，跨实例补读无法看到导入结果。
- **根治方案**：
  - 新增显式事务边界组件 [RoomTransactions.java](../../backend/src/main/java/com/allcanlisten/room/RoomTransactions.java)（基于 `TransactionTemplate` 提供 `inWriteTx` / `runWriteTx` / `inReadTx` / `inSnapshotTx`），彻底消除 Spring AOP 自调用失效问题。
  - 统一 `RoomAgentGateway`（Agent 提交、DJ 开关/租约/尾插/暂停）与 `PlaylistImportService`（建任务、批次入队、取消）全部在 `tx.inWriteTx(...)` 内持房间行锁完成检查、写入、回执/终态和 `room_events` 追加，**严格在事务提交返回后**才调用 `channel.afterExternalCommit(...)` 推送本地连接与 Redis 提示；删除绕过发件箱的 `RoomChannel.broadcastEvents(...)`。
  - 重构 `RoomService.replaceQueueItems` 为按实际变更区间的增量 diff（队尾追加仅 `INSERT` 新增行，无变化则零写入）。

### 1.2 分步根因与改动一览（第 1～7 步）

| 步骤 | 根因 | 核心修复与改动文件 |
|---|---|---|
| 1 · P0 事务与事件 | `RoomAgentGateway` 同类自调用绕过事务；导入批次/取消不写发件箱；整队删插 | 新增 `RoomTransactions.java`；重构 `RoomAgentGateway.java`、`RoomService.java`、`PlaylistImportService.java`、`RoomChannel.java`、`RoomEndpoint.java` |
| 2 · P0 身份与重入 | `SessionService` 凭 `legacyLocalId` 复用已退出账户；房间 HTTP/WS/预览未绑定成员代次；测试授权与故障注入默认暴露 | `schema.sql` 增 `rooms.owner_user_id`、`room_members.user_id`、`room_events.close_member_generation`、`agent_action_plans.actor_member_generation`；`SessionService.issueSession` 始终签发独立 `userId`；Agent/DJ 强校验 Bearer；测试开关 `app.testing.fault-injection-enabled=false`；前端新建 `src/services/session.ts` 统一会话并传递 `memberGeneration` |
| 3 · P0 幂等与计划终态 | `ENTER` 指纹漏 `nickName`；WS 缺少 `room_command_receipts` 去重；Agent 回执未绑定 `planId`；`confirm`/`cancel` 未在同锁边界单向转换；同曲独立添加生成重复 `item_id` | `schema.sql` 对 `room_queue_items` 增加 `UNIQUE (room_id, item_id)`；`RoomModels.ensureDistinctItemIds` 分配唯一条目 ID；`RoomService` 与 `RoomMediaService` 接入含规范化参数的 `room_command_receipts` 校验与 `E4009` 冲突拒绝；`MusicAgentService` 与 `RoomAgentGateway` 按固定锁序 `agent_action_plans FOR UPDATE → rooms FOR UPDATE` 单事务单向转换；前端 `ChatPanel.tsx` / `roomRequest.ts` / `useRoomPage.ts` 稳定生成 `requestId` 并支持丢响应查回执及如实反馈取消冲突 |
| 4 · P0 DJ 租约与最终校验 | `pauseDj` / `commitDjTailAppend` 未条件检验 `task_id + status='CLAIMED' + lease_expires_at > now` 及受影响行数；最后检查到落库之间存在偏好/授权变更 TOCTOU 窗口 | `schema.sql` 新增 `user_context_versions (user_id PK, profile_version, grant_version, updated_at)`；偏好/授权/共享/登出原子推进版本；`RoomAgentGateway` 在房间锁内按 `user_id ASC` 锁定成员版本并现场重验签名、到期时间与共同可播性，条件更新租约且要求 `updated == 1` |
| 5 · P0 播放轮次、个人播放与校时 | 无服务端 `play_epoch`，A→B→A 首轮迟到结束回调误切新 A；`itemToContent` 丢弃 `recordingId`，Agent 写入伪直链 `/playback`（GET 405），DJ 留空；播放器未接个人票据流；`/api/pt-service` `TIME` 404 | `schema.sql` 增 `rooms.play_epoch` / `play_epoch_started_at`；切歌/空队递增 `play_epoch`，`SET_PLAYER`/`ADVANCE_QUEUE` 校验轮次与条目 ID，无轮次旧自动切歌核对到期条件；`RoomModels.itemToContent` 保留 `recordingId` 且受控曲目不发伪直链；`RoomEndpoint` 新增 `/api/pt-service` `TIME` 及 CORS `maxAge(3600)`；前端新增 `src/services/playback.ts` 按本人 Bearer 申请票据并认证取流转本地 `blob:`（旧资源释放、个人票据不入广播），接入 `PlayerPanel.tsx` 失权暂停提示与“恢复跟听”按钮 |
| 6 · P1 重连一致快照 | `RoomService.snapshot` 为 `READ_COMMITTED`，读取中途并发提交导致快照水位与队列条数错位；订阅窗口内远端通知可能早于订阅注册被丢弃 | `RoomService.snapshot` 改为 `Isolation.REPEATABLE_READ` 只读事务，使房间/成员/队列/历史/水位落在同一 MVCC 快照；`RoomChannel.subscribe` 在订阅期间暂存远端 `onRemoteHint`，下发快照后再仅补读 `seq > snapshot.eventSeq`，关闭事件按成员代次与游标过滤 |
| 7 · P1 投票轮次与跨实例缓存 | `RecommendationService` 热缓存仅依赖进程内 `mutationEpoch`，多实例读不到另一实例刚提交的票；页面默认轮次 `round-q{queueVersion}` 与 DJ 硬编码轮次 `dj-g{gen}-s{slot}` 脱节 | `RecommendationService.buildCacheKey` 纳入按活跃听众与轮次从 DB 读取的票数摘要、画像版本水位与曝光水位（不新增外部缓存服务）；统一 `RecommendationService.canonicalRoundId(queueVersion)` 供页面、投票与 `AiDjService` 共用，保留 `dj_refill_tasks(room_id, dj_generation, slot)` 独立作租约防重键 |

---

## 二、工程取舍与设计理由

1. **显式 `TransactionTemplate` 取代同类 `@Transactional`**：避免 Spring 代理自调用静默失效；明确把模型推理、曲库搜索、音频传输和 WS/Redis 通知置于事务外，把行锁持有时间压缩到数毫秒内。
2. **全系统固定锁序 DAG（防死锁）**：所有跨表写事务严格遵循 `agent_action_plans (plan_id) → rooms (room_id) → user_context_versions (user_id ASC)` 单向加锁，杜绝确认/取消、手动点歌与 DJ 尾插之间的死锁可能。
3. **单一事务发件箱 + 轻量通知**：保留 PostgreSQL `room_events` 为唯一事件真源，Redis 仅作无状态水位提示；通知丢失、乱序或中断时由数据库按 `seq` 补读去重，契合 2 核 4 GB 单机/双进程部署预算，不引入 Kafka、分布式锁或额外常驻服务。
4. **个人播放适配采用认证取流转本地 `blob:` ObjectURL**：浏览器原生 `<audio src>` 无法附带 `Authorization: Bearer` 请求头，且 URL 查询串传票据易落入日志/引用泄漏。通过 `fetch` 携带 Bearer 申请票据并拉取受控流转为本页私有 `blob:` URL，既保护个人凭证与私有地址不进入房间广播，又支持 `<audio>` 实时拖动与旧 `blob:` 自动 `revokeObjectURL` 释放；后端 `/api/catalog/stream/{ticket}` 仍完整保留 HTTP `206 Range` 分段能力。
5. **跨实例缓存一致性不加 Redis 缓存层**：通过在 `buildCacheKey` 内执行轻量索引聚合（当前轮次活跃票数 + 画像版本水位 + 曝光水位）实现跨实例立即可见，同时保留进程内热缓存命中（实测热缓存 P95 `32.61 ms ≪ 300 ms` 门槛），零新增运维组件。
6. **诚实保留兼容边界，不开正式入口绕行**：旧版 `contract-01c.mjs` 在切歌后约 5 ms 无 `playEpoch` 立即发 `ADVANCE_QUEUE(auto)`，按 06b 验收要求保留其原始失败结果，不给正式接口开绕行开关，同时增设携带有效会话、成员代次与播放轮次的 `run-java-01c-epoch.mjs` 对照。
7. **增量队列更新与局部范围控制**：`replaceQueueItems` 改为按前后缀增量 diff，减少写放大；三条已记录的架构演进项（慢连接逐连接发送队列、离线心跳清退、导入与队列权限拆分）按 06b 方案明确暂缓，避免与本轮核心一致性改造耦合。

---

## 三、修复前后测试结果对照

| 验证项 | 修复前基线（2026-12-14 审核） | 修复后实测（06b 完成） | 状态变化 |
|---|---|---|---|
| 默认 Java 测试（`mvnw clean verify`） | 37/37 通过（退出 0） | **47/47 通过**（原 37 + 新增 10 项反例回归，退出 0） | 保持全绿 + 新增 10 项 |
| 25 项专项审计 · H2（`RoomConsistencyAuditIT`） | 4 通过 / 21 失败（退出 1） | **22 通过 / 3 失败**（仅余 3 项暂缓，退出 1） | **+18 项转绿** |
| 25 项专项审计 · PostgreSQL 16.14（`audit-consistency.ps1`） | 4 通过 / 21 失败（退出 1） | **22 通过 / 3 失败**（与 H2 逐项一致，退出 1） | **+18 项转绿** |
| 播放与校时探针（`audit-playback.mjs`） | Agent 直取 405、DJ 为空、校时 404（退出 1） | Agent/DJ 受控取流 **206 + RIFF**、校时 **200 + stamp**（退出 0） | **失败 → 通过** |
| 隔离 React 类型检查与生产构建（`tsc --noEmit && vite build`） | 临时副本通过 | **通过**（683 modules，退出 0） | 保持通过 |
| 双浏览器真实 React 播放（`verify-06b-dual-browser.mjs`） | 未跑通（Agent/DJ 无法播放） | **7/7 检查项全部通过**（双端推进/拖动/失权/恢复/重连/零泄漏，退出 0） | **未通 → 通过** |

---

## 四、25 项专项测试逐项状态（`RoomConsistencyAuditIT`）

> 测试文件完整未改：SHA-256 = `4D21EAE57CFBF43DCA428080F817D0395177CD99A2E826022A923A81EB2747FB`。
> 完整运行命令退出码为 `1`（由 3 项方案明确暂缓的用例导致，原样报告，未跳过或弱化任何断言）。

| # | 用例名 | 归属步骤 | 修复前 (H2/PG) | 修复后 H2 | 修复后 PG 16.14 | 说明 |
|---:|---|---|---|---|---|---|
| 1 | `manualWriteRollsBackOnEventFailure` | 基线对照 | PASS / PASS | **PASS** | **PASS** | 保持通过 |
| 2 | `agentWriteRollsBackOnEventFailure` | 第 1 步 | FAIL / FAIL | **PASS** | **PASS** | `RoomTransactions` 原子回滚队列、回执与事件 |
| 3 | `djToggleRollsBackOnEventFailure` | 第 1 步 | FAIL / FAIL | **PASS** | **PASS** | DJ 开关事务内原子提交/回滚 |
| 4 | `manualAddSurvivesAgentReadWriteWindow` | 第 1 步 | FAIL / FAIL | **PASS** | **PASS** | 重点反例：锁内重验 + 增量队列更新，人工歌曲保留 |
| 5 | `importQueueChangesAreRecoverableByOtherNodes` | 第 1 步 | FAIL / FAIL | **PASS** | **PASS** | 导入批次原子写 `room_events` 可跨节点补读 |
| 6 | `djAppendRollsBackOnEventFailure` | 第 1 步 | FAIL / FAIL | **PASS** | **PASS** | DJ 续歌事件失败整笔回滚 |
| 7 | `legacyIdentifierAloneDoesNotRestoreLoggedOutAccount` | 第 2 步 | FAIL / FAIL | **PASS** | **PASS** | 退出后凭旧本地 ID 仅签发新 `userId` |
| 8 | `oldSocketCannotWriteAfterSameMemberReenters` | 第 2 步 | FAIL / FAIL | **PASS** | **PASS** | 成员代次拦截旧 WS 写入 |
| 9 | `receiptCannotReportSuccessForAnotherPlan` | 第 3 步 | FAIL / FAIL | **PASS** | **PASS** | 回执指纹含 `planId`，跨计划复用返回 `E4009` |
| 10 | `cancelAndConfirmCannotBothWin` | 第 3 步 | FAIL / FAIL | **PASS** | **PASS** | `agent_action_plans FOR UPDATE` 保证单向终态 |
| 11 | `changedEnterNicknameConflictsWithReceipt` | 第 3 步 | FAIL / FAIL | **PASS** | **PASS** | HTTP 指纹含规范化 `nickName`，改名复用返回 `E4009` |
| 12 | `wsRetryDoesNotAppendTwice` | 第 3 步 | FAIL / FAIL | **PASS** | **PASS** | WS 接入 `room_command_receipts` 幂等回放 |
| 13 | `differentRequestsForSameRecordingKeepDistinctItemIds` | 第 3 步 | FAIL / FAIL | **PASS** | **PASS** | 独立点歌分配唯一 `item_id` + 唯一约束 |
| 14 | `profileChangeBetweenLastCheckAndDjCommitInvalidatesCandidate` | 第 4 步 | FAIL / FAIL | **PASS** | **PASS** | `user_context_versions` 行锁消除提交前 TOCTOU |
| 15 | `generationChangeRejectsOldPause` | 基线对照 | PASS / PASS | **PASS** | **PASS** | 保持通过 |
| 16 | `reclaimedLeaseRejectsOldPause` | 第 4 步 | FAIL / FAIL | **PASS** | **PASS** | 条件更新 `task_id + status + lease_expires_at` 且核对 `updated==1` |
| 17 | `staleAutoMustNotSkipNewTrackAtReusedIndex` | 第 5 步 | FAIL / FAIL | **PASS** | **PASS** | `play_epoch` 与无轮次到期校验拦截首轮迟到回调 |
| 18 | `historicalLeaveDoesNotCloseNewSubscription` | 第 2/6 步 | FAIL / FAIL | **PASS** | **PASS** | 关闭事件按 `close_member_generation` 与游标过滤 |
| 19 | `snapshotAndEventWatermarkDescribeSameQueue` | 第 6 步 | FAIL / FAIL | **PASS** | **PASS** | `REPEATABLE_READ` 只读快照保证水位与队列一致 |
| 20 | `secondRecommendationCacheReflectsCommittedVotes` | 第 7 步 | FAIL / FAIL | **PASS** | **PASS** | 缓存键纳入 DB 活跃票数与水位，跨实例立即可见 |
| 21 | `boundedNoticeSnapshotDoesNotLoseRecentEntries` | 基线对照 | PASS / PASS | **PASS** | **PASS** | 保持通过（`room_events=122, room_notices=62, receipts=60`） |
| 22 | `sameRequestInParallelProducesOneRename` | 基线对照 | PASS / PASS | **PASS** | **PASS** | 保持通过 |
| 23 | `slowSocketDoesNotBlockNextRoomCommand` | **方案暂缓** | FAIL / FAIL | FAIL（暂缓） | FAIL（暂缓） | 暂缓：留待独立设计有界逐连接发送队列，避免与本轮订阅改造耦合 |
| 24 | `staleMembersDoNotOccupyLastSeatAfterHeartbeat` | **方案暂缓** | FAIL / FAIL | FAIL（暂缓） | FAIL（暂缓） | 暂缓：清退联动房主转让/投票/DJ，待代次稳定后独立恢复旧版超时规则 |
| 25 | `importPermissionAloneCannotGrantManualQueueWrite` | **方案暂缓** | FAIL / FAIL | FAIL（暂缓） | FAIL（暂缓） | 暂缓：保留旧 Node/React 既有兼容行为，待产品确认是否按 R1 严格拆分 |

---

## 五、原有回归测试与契约脚本结果

| 套件 / 脚本 | 执行命令 | 退出码 | 结果与关键指标 |
|---|---|---:|---|
| Java 默认 + 反例回归 | `.\mvnw.cmd -B -ntp clean verify` | `0` | **47/47 通过**（`AgentServiceTest` 5、`AiDjServiceTest` 6、`CatalogServiceTest` 5、`RecommendationServiceTest` 6、`PlaylistImportTest` 3、`RoomEventSyncTest` 2、`RoomServiceTest` 10、`RoomConsistencyRegressionTest` 10） |
| 01a 房间基础契约 | `node benchmarks/rooms/run-java.mjs` | `0` | **PASS**（建房、入房、改名、权限与旁观隔离） |
| 01b 生命周期契约 | `node benchmarks/rooms/run-java-01b.mjs` | `0` | **PASS**（临时房/常驻房、转让、离房、删除与旧连接关闭） |
| 01c 播控队列聊天（旧夹具原样保留） | `node benchmarks/rooms/run-java-01c.mjs` | `1` | **按预期在 `contract-01c.mjs:160` 拦截**：旧夹具在 `SET_QUEUE_INDEX(1)` 后约 5 ms 立即发送无 `playEpoch` 的 `ADVANCE_QUEUE(auto)`，被服务端真实到期校验拒绝；未开绕行开关 |
| 01c-epoch 播控对照（有效会话 + 轮次） | `node benchmarks/rooms/run-java-01c-epoch.mjs` | `0` | **PASS**（认证会话、`memberGeneration`、`playEpoch` 递增、旧轮次 `SET_PLAYER`/`ADVANCE_QUEUE` 拦截、当前轮次自动切歌与单曲循环） |
| 02a 曲库与个人票据隔离 | `node benchmarks/catalog/verify-02a.mjs` | `0` | **PASS**（同名异版、200/206 Range、跨用户盗票 403、共享实时撤权、登出吊销 401） |
| 02b 房主失权暂停与恢复对齐 | `node benchmarks/catalog/verify-02b.mjs` | `0` | **PASS**（`member_still_playing=t1, room_disturbed=false, stale_t1_discarded=true, aligned_to=t2`） |
| 03 双实例同步与 P99 基准 | `node benchmarks/rooms/verify-03-dual-instance.mjs` | `0` | **PASS**（详见第六节） |
| 04 Music Agent 评测与 SSE | `node evals/agent/run-eval.mjs` | `0` | **PASS**（本地规划器 8/8 通过，0 越权/错删/虚报，预览 P50 `58 ms`、P95 `105 ms ≤ 500 ms`） |
| 05 群体推荐与热缓存延迟 | `node evals/recommend/run-eval.mjs` | `0` | **PASS**（模拟留出集 NDCG@10 `0.4612`、房间最低成员命中率均值 `0.80`；3 人实时投/撤/离房通过、0 隐私泄漏；热缓存 100/100 命中，P50 `17.63 ms`、P95 **`32.61 ms ≤ 300 ms`**） |
| 06 AI DJ 双实例与切歌基准 | `node evals/dj/run-eval.mjs` | `0` | **PASS**（详见第六节） |
| 播放与校时协议探针 | `node benchmarks/rooms/audit-playback.mjs` | `0` | **PASS**（`agent`: `directGet=empty, ticketRange=206, magic=RIFF`; `dj`: `directGet=empty, ticketRange=206, magic=RIFF`; `timeSync=200, timeSyncStampOk=true`） |
| 前端隔离构建 | 临时目录 `pnpm install --offline --frozen-lockfile --ignore-scripts && pnpm run build` | `0` | **PASS**（`tsc --noEmit` 0 错误 + `vite build` 683 modules） |

---

## 六、PostgreSQL 16.14 并发、双实例同步与性能测量

### 6.1 PostgreSQL 16.14 专项一致性审计（最终代码定版后复跑）

- 命令：`pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`
- 数据库：临时回环 PostgreSQL 16.14（自动 `initdb` / 启动 / 停止 / 清理）
- 结果：**22/25 通过，3 失败（仅余 3 项暂缓），0 错误，0 跳过**；与 H2 结果逐项完全一致。

### 6.2 双 Java 实例 + PostgreSQL 16 + RESP2 通知与故障注入（03）

- 双向改名、播控、聊天、权限、旁观隔离（0 泄漏）、跨实例离房即时关闭旧连接：通过。
- 14 人并发抢最后 1 席位仅 1 人成功；并发自动推进仅切歌 1 次：通过。
- Redis 中断降级数据库补读追平：**`82.2 ms`**（≪ 10 s）；Redis 恢复后追平：**`34.3 ms`**。
- 实例 B 重启重连恢复最终快照且 0 历史切歌重放：通过。
- **跨节点事件 P99（20 房 × 50 改名 = 1,000 事件）**：送达 `1000/1000`，丢失 `0`，重复 `0`，越权 `0`；P50 `104.72 ms`、P95 `261.63 ms`、**P99 `328.87 ms ≤ 500 ms`**（Max `368.58 ms`）。

### 6.3 双 Java 实例 + PostgreSQL 16 AI DJ 竞争与手动切歌基准（06）

- 双实例同槽位竞争仅尾部追加 1 首；全部 6 类在途变化拦截（`QUEUE_CHANGED`、`MEMBERS_CHANGED`、`PREFERENCES_CHANGED`、`GRANTS_CHANGED`、`OWNER_TRANSFER_DISABLE`、`PAUSED_MODEL_UNAVAILABLE_MANUAL_SKIP_OK`）通过。
- **交替 5 轮手动切歌 P95（每轮每模式 20 次，共 200 次）**：
  - DJ 关闭各轮 P95：`16.21, 15.93, 16.60, 16.04, 16.22 ms` → **中位数 `16.21 ms`**
  - DJ 开启各轮 P95：`15.87, 15.97, 16.02, 16.18, 16.13 ms` → **中位数 `16.02 ms`**
  - **P95 比值 = `0.988x`（`-1.2% ≤ +20%`）**，人工点歌丢失 **`0`**。

---

## 七、React 双浏览器真实播放与首播延迟验证

### 7.1 双独立 Chromium 实例全链路实测（`benchmarks/rooms/verify-06b-dual-browser.mjs`）

在真实 `rooms.jar` + 隔离构建的生产 React 前端 + 两个独立 `BrowserContext`（Alice 房主、Bob 成员）下全部 7 项通过（退出码 `0`）：

1. **双端入房与校时**：两端均成功入房并挂载 Shikwasa 播放器，网络层观测到 `POST /api/pt-service`（`TIME`）返回 **`200`**。
2. **Agent 界面点歌 + 双端真实播放**：Alice 在聊天面板切到“AI 助手”输入“来1首夜间写代码的纯音乐”→ 预览卡渲染 → 点击“确认执行”→ 两端队列同步新增第 4 首 → 点击播放后，两端均通过个人票据认证流加载 `blob:` 音频且真实 `<audio>.currentTime` 持续推进（Alice `0s → 0.339s`，Bob `0s → 0.343s`，`duration = 2s`）。
3. **AI DJ 开关续歌 + 双端真实播放**：Alice 点击“开启 AI DJ”→ 队尾自动补入第 5 首 → 两端通过个人票据流真实播放且进度持续推进（Alice `0.488s → 0.827s`，Bob `0.493s → 0.828s`，`duration = 2s`）。
4. **真实进度条拖动同步**：切到 8 秒受控共享录音，Alice 拖动 `.shk-bar_wrap` 至 ~68% 处 → Alice 跳转至 **`5.319 s`**，Bob 自动同步至 **`5.041 s`**。
5. **单端失权隔离**：Alice 切到仅自己可见的 10 秒私有录音 → Alice 正常播放并持续推进（`0s → 0.957s`）；Bob 申请票据返回 `403` → **仅 Bob 页面出现失权暂停提示条**（`[data-testid="following-paused-banner"]`）并暂停本机跟听，未向房间发送暂停/切歌干扰，Alice 未受任何中断。
6. **切歌后点击“恢复跟听”追上新歌**：Alice 切回 8 秒共享录音 → Bob 在点击前保持本机暂停 → Bob 点击 **`[data-testid="resume-following-btn"]`（恢复跟听）** → 提示条消失，Bob 重新申请新曲目票据并恢复真实播放（`0s → 0.450s`）。
7. **断线重连与隐私零泄漏**：Bob 整页重载重连后完整恢复 5 首队列与个人播放；全程抓包检查所有 WS 发送/接收帧，个人流地址（`/api/catalog/stream/`）与 `blob:` 泄漏数 = **`0`**，未捕获页面异常 = **`0`**。

### 7.2 自建曲库受控取流 vs 直链首播延迟（5 轮交替真实 Chromium，`benchmarks/catalog/bench-first-play.mjs`）

- **环境**：同源代理（模拟生产 Nginx `/api/*` 转发至 `rooms.jar`）+ 同规格 2 秒 WAV 音频，预热双路径后交替跑 5 轮 × 每模式 12 次（共 120 次 `<audio>` `canplay` + `play()`）。
- **逐轮 P95 数据**：
  - 直链基线（direct）：`115.8, 121.4, 100.9, 108.8, 106.4 ms` → **中位数 `108.8 ms`**
  - 受控自建流（controlled）：`110.2, 149.2, 111.4, 111.6, 106.8 ms` → **中位数 `111.4 ms`**
- **结论**：失败数 **`0 / 120`**，**P95 比值 = `1.024x`（`+2.4% ≤ +20%` 门槛）**。
- **附注（跨端口开发态发现）**：首次在跨端口直连且未预热受控路径时，未缓存的 CORS `OPTIONS` 预检导致受控路径多出两轮预检（比值 `1.939x`）；已为 `RoomEndpoint.addCorsMappings` 增加 `.maxAge(3600)` 缓存预检结果，生产同源 Nginx 下无预检开销。

---

## 八、剩余风险、暂缓事项、阶段 07 前置条件与状态边界

### 8.1 明确暂缓项与剩余风险

1. **慢连接隔离（`slowSocketDoesNotBlockNextRoomCommand`）**：当前 `RoomChannel` 仍在分段锁内同步 `session.sendMessage`。扩大并发前需独立实现逐连接有界发送队列与慢消费者断开补读。
2. **离线成员心跳清退（`staleMembersDoNotOccupyLastSeatAfterHeartbeat`）**：需在成员代次稳定后独立恢复 30 分钟无心跳清退，并联动处理房主转让、投票作废与 DJ 停用。
3. **导入权限与手动加歌权限拆分（`importPermissionAloneCannotGrantManualQueueWrite`）**：当前保留旧 Node/React 允许任一权限触发 `APPEND_QUEUE` 的兼容语义，待产品确认是否按 R1 严格拆分后再联动修改前后端与契约。
4. **表增长裁剪与过旧游标快照恢复**：`room_events`、`room_notices`、`room_command_receipts` 尚无周期裁剪任务；当历史裁剪上线时需配合游标过旧自动触发全量快照恢复。
5. **外部歌单解析、旧上传/播客适配、真实付费模型与真实第三方音源**：外部歌单导入入口仍返回未启用提示；网易云 OpenAPI `search/song/get/v2` 因 AppID 权限（`code=300`）仍属外部阻塞；Agent/推荐仅验证本地规划器与模拟留出集。

### 8.2 阶段 07（部署演练与迁移）前置条件

1. **旧库显式迁移与回滚演练**：已知在旧 Node PG 表结构上直接执行新 `schema.sql` 会因 `room_members.joined_seq` 等列与主键差异失败（退出码 3）；阶段 07 必须先编写并验证幂等迁移脚本（补齐 `owner_user_id`、`user_id`、`joined_seq`、`play_epoch`、`user_context_versions`、`UNIQUE(room_id, item_id)` 等）及回滚方案。
2. **容器编排与资源预算实测**：更新 `deploy/compose.yml` 与 `docker/web-nginx.conf` 编排 Java + Redis + React（同源代理 `/api/` 与 `/ws`），在 2 核 4 GB 预算内验证 Java 容器内存 `≤ 640 MiB` 与休眠唤醒。
3. **跨设备（桌面 + 手机）端到端演示与面试速读整理**：阶段 07 统一完成移动浏览器演示并更新 `docs/INTERVIEW.md`。

### 8.3 交付状态矩阵

| 类别 | 具体内容 |
|---|---|
| **已实现** | 06b 全部 7 步后端与前端改造：`RoomTransactions`、增量 `replaceQueueItems`、发件箱原子提交、服务端会话与 `memberGeneration`、测试开关隔离、HTTP/WS/Agent 回执与计划单向终态、唯一 `item_id`、`user_context_versions` 锁与 DJ 租约条件栅栏、`play_epoch` 与 `pt-service/TIME`、个人播放适配层 `playback.ts` 与失权恢复 UI、`REPEATABLE_READ` 快照与订阅暂存、跨实例投票缓存键与统一 `canonicalRoundId` |
| **已验证** | 47/47 Java 默认与反例回归；H2 与 PostgreSQL 16.14 双库 22/25 专项审计；01a、01b、01c-epoch、02a、02b、03 双实例同步与 P99（`328.87 ms`）、04 Agent（8/8，P95 `105 ms`）、05 推荐热缓存（P95 `32.61 ms`）、06 双实例 DJ（P95 比值 `0.988x`）；播放探针（206/RIFF + TIME 200）；隔离 React 类型检查与构建；双浏览器真实 React 播放/拖动/失权/恢复/重连（7/7，0 泄漏）；同源 5 轮交替首播 P95（比值 `1.024x`，0 失败） |
| **未验证** | 真实付费 LLM 线上对比、真实用户历史反馈推荐效果、旧库迁移脚本与回滚、Nginx/Compose 容器 2C4G 内存上限、手机端真机实测与跨主机网络延迟 |
| **失败（已说明）** | 3 项方案明确暂缓的审计用例（`slowSocketDoesNotBlockNextRoomCommand`、`staleMembersDoNotOccupyLastSeatAfterHeartbeat`、`importPermissionAloneCannotGrantManualQueueWrite`）；以及依赖无轮次立即自动切歌的旧夹具 `benchmarks/rooms/run-java-01c.mjs`（已提供携带会话与轮次的 `run-java-01c-epoch.mjs` 对照通过） |
| **外部阻塞** | 网易云 OpenAPI `search/song/get/v2` 因 AppID 未获接口授权返回 `code=300`；新服务器 ICP 备案未完成 |
| **已部署** | **无**（本轮严格限定本地开发与隔离测试，未提交、未推送、未触碰线上环境） |
