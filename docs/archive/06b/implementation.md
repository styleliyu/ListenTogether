# 06b 实施与复核交接存档

以下保留 2026-12-14 至 15 日的七步实施记录和当时的接手说明。原报告的签收判断已被[独立复核](../../evidence/2026-12-15-06b-review.md)更新。后续工作见[当前进度](../../HANDOFF.md#当前进度)。

## 06b 独立复核记录

- **接手点**　先修清空队列后添加公共直链仍加载旧录音。双端显示新标题，播放器加载的音频摘要都与删除的文件吻合。先跑 `Room06bBoundaryIT` 和 `node benchmarks/rooms/verify-06b-dual-browser.mjs --empty-refill`，当前均退出 1。接着处理等锁期间 DJ 租约到期、队尾重复结束、播放中取消共享，再按报告处理 WS 参数冲突、导入终态和迟到投票。
- **验证**　隔离副本 clean verify 47/47 退出 0，PG 单跑回归 10/10 退出 0。H2 和 PostgreSQL 各自的原基线 22/25、已有追加反例 2/11、新增边界 2/4，三组均退出 1。加强版双端 7 项、双实例重启及四项性能通过。附加的 `--live-revoke` 和 `--empty-refill` 各退出 1。旧 01c 原样退出 1，轮次版及临时延时对照退出 0。
- **写入与边界**　main / 7ed9ba3 加未提交文件。仅新增 Room06bBoundaryIT、补 PG 测试入口、加强双端和双实例脚本、写入证据、交接和面试速读。保留既有 Room06bReviewIT 和原 25 项。未改业务代码，未提交、推送或部署，无本次复核进程待接管。未操作 06c 数据库。阶段 07 仍需独立演练。

## 原实施记录

2026-12-14 正在执行 [06b 房间一致性与个人播放修复方案](../../plans/06b-consistency-and-playback.md)（7 步顺序推进）。

- **第 1 步（P0 事务与事件）已完成并双库复验**：
  - 改动模块：`backend/src/main/java/com/allcanlisten/room/`（新增 `RoomTransactions.java`，重构 `RoomAgentGateway.java`、`RoomService.java`、`PlaylistImportService.java`、`RoomEndpoint.java`、`RoomChannel.java`）。
  - 根因修复：用 `RoomTransactions`（`TransactionTemplate`）消除 `RoomAgentGateway` 的同类内部调用绕过 `@Transactional` 代理问题，提交后才调用 `channel.afterExternalCommit`；`RoomService.replaceQueueItems` 改为按变更区间增量更新（队尾追加不删已有行）；`PlaylistImportService` 批次提交与取消原子写入 `room_events` 并在提交后通知，移除绕过发件箱的本地直推 `broadcastEvents`。
  - 实测结果：
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT#manualWriteRollsBackOnEventFailure+agentWriteRollsBackOnEventFailure+djToggleRollsBackOnEventFailure+manualAddSurvivesAgentReadWriteWindow+importQueueChangesAreRecoverableByOtherNodes+djAppendRollsBackOnEventFailure' test`（H2）：**6/6 通过**，退出码 `0`（原 1 通过 5 失败）。
    - `.\mvnw.cmd -B -ntp test`（默认回归）：**37/37 通过**，退出码 `0`。
    - `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（临时 PostgreSQL 16.14）：**9/25 通过、16 失败**（原 4/25；Step 1 全部 5 项失败在真实 PG 16 转绿，其余 16 项为待修的第 2～7 步及 3 项暂缓用例），退出码 `1`。
- **第 2 步（P0 身份与重入）已完成并双库复验**：
  - 改动模块：`backend/src/main/resources/{schema.sql,application.properties}`、`catalog/{SessionService,CatalogEndpoint,CatalogService}`、`room/{RoomModels,RoomCommand,RoomEventStore,RoomService,RoomMediaService,RoomChannel,RoomEndpoint,RoomAgentGateway}`、`agent/{AgentModels,MusicAgentService,MusicAgentEndpoint,MusicAgentPlanner,AiDjService,AiDjEndpoint}`、`recommend/RecommendationService`、`src/services/{session.ts,request.ts,roomRequest.ts,agentRequest.ts,djRecommendRequest.ts}`、`src/hooks/useRoomPage.ts`、`src/types/index.ts`、`evals/{agent,recommend,dj}/run-eval.mjs`、新增 `RoomConsistencyRegressionTest.java`。
  - 根因修复：`SessionService.issueSession` 始终签发独立 `userId`，不再凭 `legacyLocalId` 恢复已退出账户；房间成员与事件引入 `user_id` 绑定与成员代次（`joined_seq` / `close_member_generation`），旧连接、旧预览、跨房消息与已退出会话全部拒绝；Agent 与 DJ 入口强制校验 Bearer 会话；测试授权与故障注入统一隔离在 `app.testing.fault-injection-enabled=false` 开关后；React 全链路共用 `src/services/session.ts` 服务端会话并传递 `memberGeneration`。
  - 实测结果：
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT#legacyIdentifierAloneDoesNotRestoreLoggedOutAccount+oldSocketCannotWriteAfterSameMemberReenters+historicalLeaveDoesNotCloseNewSubscription' test`（H2）：**3/3 通过**，退出码 `0`。
    - `.\mvnw.cmd -B -ntp test`（默认 37 项 + 新增 5 项反例回归）：**42/42 通过**，退出码 `0`。
    - `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（临时 PostgreSQL 16.14）：**12/25 通过、13 失败**（原 9/25；Step 2 两项及 `historicalLeaveDoesNotCloseNewSubscription` 在 PG 16 转绿），退出码 `1`。
- **第 3 步（P0 幂等与计划终态）已完成并双库复验**：
  - 改动模块：`schema.sql`、`room/{RoomModels,RoomService,RoomMediaService,RoomAgentGateway,PlaylistImportService}`、`agent/MusicAgentService`、`src/components/room/ChatPanel.tsx`、`src/services/roomRequest.ts`、`src/hooks/useRoomPage.ts`、`RoomConsistencyRegressionTest.java`。
  - 根因修复：`room_queue_items` 增加 `UNIQUE (room_id, item_id)` 并统一独立条目 ID 分配；HTTP 指纹补齐 `nickName` 与规范化权限；`RoomMediaService` 接入 `room_command_receipts` 去重与参数冲突校验；`MusicAgentService.confirm`/`cancel` 在单事务内按固定锁序（`agent_action_plans FOR UPDATE` → `rooms FOR UPDATE`）完成单向状态转换与含 `planId` 指纹的回执校验；React 侧为操作生成稳定 `requestId`，并在丢响应与取消冲突时如实核实和展示结果。
  - 实测结果：
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT#receiptCannotReportSuccessForAnotherPlan+cancelAndConfirmCannotBothWin+changedEnterNicknameConflictsWithReceipt+wsRetryDoesNotAppendTwice+differentRequestsForSameRecordingKeepDistinctItemIds' test`（H2）：**5/5 通过**，退出码 `0`。
    - `.\mvnw.cmd -B -ntp test`（默认 37 项 + 新增 6 项反例回归）：**43/43 通过**，退出码 `0`。
    - `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（临时 PostgreSQL 16.14）：**17/25 通过、8 失败**（原 12/25；Step 3 全部 5 项在 PG 16 转绿，剩余 5 项待修 + 3 项暂缓），退出码 `1`。
- **第 4 步（P0 DJ 最终校验与租约栅栏）已完成并双库复验**：
  - 改动模块：`schema.sql`（新增 `user_context_versions`）、`catalog/{SessionService,CatalogService}`、`recommend/RecommendationService`、`room/RoomAgentGateway`、`RoomConsistencyRegressionTest.java`。
  - 根因修复：`SessionService`、`CatalogService`、`RecommendationService` 在偏好更新/清除、反馈重建、平台授权/个人共享变更及登出时原子推进可锁定的 `user_context_versions`；`RoomAgentGateway.commitDjTailAppend` 在 `rooms` 行锁内按固定锁序（`user_id ASC`）锁定成员版本并现场重验签名、过期时间和共同可播性，提交与暂停均条件校验 `task_id`、`status='CLAIMED'` 与 `lease_expires_at > now` 且受影响行数必须为 1。
  - 实测结果：
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT#reclaimedLeaseRejectsOldPause+profileChangeBetweenLastCheckAndDjCommitInvalidatesCandidate+generationChangeRejectsOldPause+djAppendRollsBackOnEventFailure' test`（H2）：**4/4 通过**，退出码 `0`。
    - `.\mvnw.cmd -B -ntp test`（默认 37 项 + 新增 7 项反例回归）：**44/44 通过**，退出码 `0`。
    - `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（临时 PostgreSQL 16.14）：**19/25 通过、6 失败**（原 17/25；Step 4 两项在 PG 16 转绿，剩余 3 项待修 + 3 项暂缓），退出码 `1`。
- **第 5 步（P0 播放轮次、个人播放适配与校时兼容）已完成并双库复验**：
  - 改动模块：`schema.sql`（`rooms.play_epoch` / `play_epoch_started_at`）、`room/{RoomModels,RoomCommand,RoomService,RoomMediaService,RoomAgentGateway,PlaylistImportService,RoomEndpoint}`、`agent/MusicAgentPlanner`、`src/services/playback.ts`（新增）、`src/types/index.ts`、`src/stores/roomStore.ts`、`src/hooks/{roomPageHelpers.ts,useAudioPlayer.ts,useRoomPage.ts}`、`src/components/room/PlayerPanel.tsx`、`src/pages/RoomPage/RoomPage.tsx`、`benchmarks/rooms/audit-playback.mjs`、`RoomConsistencyRegressionTest.java`。
  - 根因修复：服务端维护单调递增 `play_epoch` 并在切歌/空队时推进，`SET_PLAYER` 与 `ADVANCE_QUEUE` 校验 `playEpoch` 与条目 ID，无轮次旧自动切歌在服务端核对到期条件；`RoomModels.itemToContent` 保留 `recordingId` 且受控录音不再下发伪直链；新增 `/api/pt-service` `TIME` 校时接口；React 新增个人播放适配层 `playback.ts`，按本人 Bearer 会话申请票据并认证取流，释放旧 `blob:` 资源且不向房间广播个人票据/私有地址，接入失权暂停提示与“恢复跟听”按钮。
  - 实测结果：
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT#staleAutoMustNotSkipNewTrackAtReusedIndex' test`（H2）：**1/1 通过**，退出码 `0`。
    - `.\mvnw.cmd -B -ntp package`（默认 37 项 + 新增 8 项反例回归）：**45/45 通过**，退出码 `0`。
    - `node benchmarks/rooms/audit-playback.mjs`（实测 `rooms.jar`）：Agent/DJ 受控取流均为 `206` + `RIFF`，`pt-service/TIME` 返回 `200` 且含 `stamp`，退出码 `0`。
    - `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（临时 PostgreSQL 16.14）：**20/25 通过、5 失败**（原 19/25；Step 5 目标用例在 PG 16 转绿，仅剩 Step 6/7 共 2 项待修 + 3 项暂缓），退出码 `1`。
- **第 6 步（P1 重连一致快照与订阅暂存）已完成并双库复验**：
  - 改动模块：`room/RoomService.java`、`room/RoomChannel.java`、`RoomConsistencyRegressionTest.java`。
  - 根因修复：`RoomService.snapshot` 改为 `Isolation.REPEATABLE_READ` 只读事务，使房间、成员、队列、历史与事件水位落在同一数据库 MVCC 快照；`RoomChannel.subscribe` 订阅窗口内暂存远端 `onRemoteHint`，先下发一致快照再仅补读严格高于快照水位的事件，历史 `LEAVE` 严格按成员代次与游标过滤。
  - 实测结果：
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT#snapshotAndEventWatermarkDescribeSameQueue+historicalLeaveDoesNotCloseNewSubscription' test`（H2）：**2/2 通过**，退出码 `0`。
    - `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（临时 PostgreSQL 16.14）：**21/25 通过、4 失败**（原 20/25；Step 6 两项全绿，仅剩 Step 7 的 1 项待修 + 3 项暂缓），退出码 `1`。
- **第 7 步（P1 统一投票轮次与跨实例缓存一致性）已完成并双库复验**：
  - 改动模块：`recommend/RecommendationService.java`、`agent/AiDjService.java`、`room/RoomAgentGateway.java`、`src/services/djRecommendRequest.ts`、`src/components/room/DjRecommendBar.tsx`、`RoomConsistencyRegressionTest.java`。
  - 根因修复：`RecommendationService.buildCacheKey` 纳入按当前活跃听众与轮次从数据库读取的票数摘要、画像版本水位与曝光水位，无需新增缓存服务即可实现跨实例投/撤票与离房立即可见且保留热缓存命中；统一提供 `RecommendationService.canonicalRoundId(queueVersion)`（`round-q{queueVersion}`）供页面、投票与 `AiDjService` 共用，保留 `dj_refill_tasks(room_id, dj_generation, slot)` 独立作租约防重键。
  - 实测结果：
    - `.\mvnw.cmd -B -ntp clean verify`（默认 37 项 + 新增 10 项反例回归）：**47/47 通过**，退出码 `0`。
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT' test`（H2）：**22/25 通过、3 失败**（退出码 `1`，仅余方案明确暂缓的 3 项，18 项修复目标全绿）。
    - `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（临时 PostgreSQL 16.14）：**22/25 通过、3 失败**（退出码 `1`，与 H2 逐项一致）。
    - 隔离目录 `pnpm install --offline --frozen-lockfile --ignore-scripts && pnpm run build`（`tsc --noEmit && vite build`）：**通过**，退出码 `0`（683 modules）。
- **第 8 步（全量回归、双浏览器真实播放、性能基准与独立验收报告）已完成**：
  - 实测结果：
    - `.\mvnw.cmd -B -ntp package`：**47/47 通过**，退出码 `0`（含 `RoomEndpoint` CORS `maxAge(3600)` 补强）。
    - `.\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT' test`（H2）与 `pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1`（PostgreSQL 16.14）：均 **22/25 通过、3 失败**（仅余 3 项暂缓用例，退出码 `1`，测试源码 SHA-256 与基线逐字节一致）。
    - 契约与评测回归：`run-java.mjs`（01a）、`run-java-01b.mjs`（01b）、`run-java-01c-epoch.mjs`（01c 会话+轮次对照）、`verify-02a.mjs`（02a）、`verify-02b.mjs`（02b）、`verify-03-dual-instance.mjs`（03，1000/1000 送达、P99 `328.87 ms ≤ 500 ms`）、`evals/agent/run-eval.mjs`（04，8/8，P95 `105 ms`）、`evals/recommend/run-eval.mjs`（05，热缓存 P95 `32.61 ms ≤ 300 ms`）、`evals/dj/run-eval.mjs`（06，5 轮交替切歌 P95 比值 `0.988x ≤ 1.20x`、0 丢歌）、`audit-playback.mjs`（206+RIFF、TIME 200）全部退出 `0`；旧无轮次立即切歌夹具 `run-java-01c.mjs` 按预期在 `contract-01c.mjs:160` 退出 `1`（未开绕行）。
    - 双浏览器真实 React 播放（`benchmarks/rooms/verify-06b-dual-browser.mjs`）：**7/7 通过**（退出码 `0`，Agent/DJ 双端真实播放推进、拖动同步、单端失权仅停失权端、切歌后“恢复跟听”追平、重连快照一致、0 WS 凭证泄漏）；同源 5 轮交替首播基准（`benchmarks/catalog/bench-first-play.mjs`）：0 失败，P95 比值 **`1.024x ≤ 1.20x`**（退出码 `0`）。
    - 独立验收报告已输出至 [docs/evidence/2026-12-14-06b-acceptance.md](../../evidence/2026-12-14-06b-acceptance.md)。

审核阶段新增 `RoomConsistencyAuditIT`、`benchmarks/rooms/audit-consistency.ps1`、`benchmarks/rooms/audit-playback.mjs`、审核报告与[逐项结果](../../evidence/2026-12-14-audit-results.json)。此前阶段的记录保留为已覆盖场景的证据。

| 项目 | 接手时需要知道的内容 |
|---|---|
| 任务与状态 | 原 7 步实现与[原验收报告](../../evidence/2026-12-14-06b-acceptance.md)已留存。[后续复核](../../evidence/2026-12-15-06b-review.md)发现阻塞，06b 待修复复验 |
| 必读范围 | [06b 独立验收报告](../../evidence/2026-12-14-06b-acceptance.md)、[06b 修复方案](../../plans/06b-consistency-and-playback.md)、[R1～R6](../../PRD.md)、[写入边界和 D1～D6](../../DESIGN.md) |
| 工作区与改动 | `D:\AIdeas\AllCanListen`，`main`，`7ed9ba3`。保留全部既有未提交改动；已完成 06b 全部 7 步后端/前端/测试改造并产出 `backend/target/rooms.jar` |
| 最近验证与证据 | 47/47 Java 默认+回归退出 0；H2 与 PG 16.14 均 22/25 通过（仅余 3 项暂缓，退出 1）；01a/01b/01c-epoch/02a/02b/03/04/05/06/播放探针/隔离构建/双浏览器 7 项实测/首播 5 轮基准全绿 |
| 阻塞与运行任务 | 无待接管进程，临时数据库与浏览器均已清理。外部阻塞：网易云 OpenAPI `code=300` 与新服务器备案未完成 |
| 下一步 | 按当前进度先复现错歌，完成 06b 阻塞项复验后再评估 07 |
| 授权范围 | 仅本地隔离验证。暂不提交、推送或部署（新服务器 ICP 备案未完成），不连生产数据库，不用真实音源或付费模型凭据 |

## 原交接的环境与兼容记录

- 2026-12-14 主目录为 main / 7ed9ba3。新建工作树可能缺失未提交的 Java 后端、授权接入和项目文档。
- 旧后端曾用 Node 22.24.0 通过类型检查和 28 项网易云离线测试。Node 26 安装 SQLite 原生依赖曾失败。复跑旧后端时优先与 [server/Dockerfile](../../../server/Dockerfile) 的 Node 版本对齐。真实平台播放另验。
- [旧版改名复现](../../evidence/room-rename.md)记录两个 Node 进程共用 SQLite 仍只能观察本地广播的现象。Java 双实例结果见 [03 验证记录](../../evidence/03-dual-instance.md)。
- 设计走查曾提出授权变化、DJ 延迟、重连与成员退出交错的反例。各场景后续覆盖范围以[复核索引](../../evidence/README.md)为准。共用主机按 2 核 4 GB 规划，阶段 07 在隔离环境另验。
