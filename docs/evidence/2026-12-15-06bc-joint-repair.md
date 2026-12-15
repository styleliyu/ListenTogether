# 06b 与 06c 联合整合与全面修复验收报告

2026-12-15 · **本地隔离联合修复全部复验通过，待 Codex 独立复核与真实 Redis 环境补验。** 本报告为独立新增记录，完整保留两轮历史复核结论（[06b 复核](2026-12-15-06b-review.md)、[06c 复核](2026-12-15-06c-review.md)）及逐例原始数据，不覆盖任何修前失败记录。本轮可机核逐例结果与文件摘要见 [2026-12-15-06bc-joint-results.json](2026-12-15-06bc-joint-results.json)。

## 结论摘要

- **整合范围**：以主目录 `D:\AIdeas\AllCanListen`（`main / 7ed9ba3` + 工作区未提交改动）为唯一写入目录，三方核对并整合 `D:\AIdeas\AllCanListen-06c`（基线树 `c7fdca1be556987458690436627b2b57e913610b`）的 20 项非文档增量（`RoomChannel`、`RoomService` 按方法三方合并；其余 18 项直接移植），保留网易云、Vite、部署脚本与其他既有改动；`D:\AIdeas\AllCanListen-06c` 全程只读未修改。
- **修复完成度**：[联合修复计划](../plans/06bc-joint-repair.md) 中的 **6 组 P0、7 组 P1 与 1 个异步测试夹具时序问题**全部完成根因修复并复验通过。
- **验证覆盖**：H2 与临时 PostgreSQL 16 全部自动化套件、离线前端构建与重连策略单测、01～06 契约与评测、受控播放探针、4 组单节点双浏览器真实页面回放、双实例压测及新增的双节点双浏览器（临时 PG 16 + RESP2 模拟通知）全部达标。
- **未验证 / 外部阻塞**：宿主机无 `redis-server`、Docker 及已安装的 WSL 发行版，**真实 Redis 集群/单机**与**跨主机多机网络**仍标为环境阻塞/未验证；**导入权限与手动队列写入拆分**（`importPermissionAloneCannotGrantManualQueueWrite`）按既定范围保留为待产品拍板项；**阶段 07 迁移与部署**不在本轮范围内。未执行 `git commit`、`git push` 或部署。

## 13 组问题与 1 个测试时序问题逐项结论

| 编号 | 级别 | 修前状态 | 根因与修复方案 | 修后验证 |
|---|---|---|---|---|
| 慢端夹具时序 | 测试夹具 | 06c 异步发送下，慢端 `sendMessage` 桩在初始快照未发完前挂载，偶发阻断首包 | 在 `RoomConsistencyAuditIT.slowSocketDoesNotBlockNextRoomCommand` 订阅后显式 `awaitIdle` 等待初始快照落盘发送完成，再拦截 `ROOM_INFO` 改名帧 | 原审计 H2/PG 稳定 24/25；新增 `RoomJointRepairTest.step0SlowSocketFixtureRepeats20TimesDeterministically` 连续 20/20 通过 |
| B1 清空再追加错歌 | P0 | 清空队列后追加直链，`rooms.content` 保留旧 `recordingId`，前端回落加载已删录音 | 区分无队列旧播客（`base == null`）与已清空队列（`items.isEmpty()`）：删空清除 `content` 并推进 `playEpoch`；手动/Agent/DJ/导入四入口从空队补首条时同步 `content`、`currentItemId`、`playEpoch`；`playback.ts`、`useAudioPlayer.ts`、`useRoomPage.ts` 在存在当前队列项时严格以当前项选源、空队销毁播放器 | `Room06bBoundaryIT` H2/PG 4/4；`RoomJointRepairTest.step1B1...` 覆盖 4 入口与旧播客对照；双浏览器 `--empty-refill` 两端 WAV SHA-256 均为 `public/public` |
| B2 过期 DJ 提交 | P0 | `commitDjTailAppendInTx` 与 `pauseDjInTx` 在 `lockRoom` 前读取时钟，等锁跨租约后仍命中条件更新 | `RoomAgentGateway` 保持既有锁序，改在取得 `lockRoom` 后读时钟，并在 `lockAndComputeLiveRoomContextSignature` 之后、最终条件 `UPDATE dj_refill_tasks` 前再次用新 `System.currentTimeMillis()` 校验 `lease_expires_at > commitNow` | `Room06bReviewIT` 两项锁等待过期反例 H2/PG 全过；新增 `step1B2...` 覆盖等待 `user_context_versions` 锁期间过期与接管者成功一次 |
| B3 曲终重复处理与空队异常 | P0 | 队尾暂停沿用旧 `playEpoch`、`playEpoch == 1` 绕过旧版校验、`PAUSED` 状态仍响应 `auto`、空队下标越界 | `RoomMediaService.advanceQueue` 先判空队且 `direction="auto"` 必须 `PLAYING`；`pauseQueueAtEnd` 推进 `playEpoch` 与 `playEpochStartedAt`；`isLegacyAutoAdvanceAllowed` 统一按 `contentStamp + (now - anchor) * rate` 计算有效播放时长（兼顾 seek 与保护窗口，不因 `playEpoch == 1` 绕过） | `Room06bReviewIT` 3 项 + `Room06bBoundaryIT` 3 项 H2/PG 全过；新增 `step1B3...`（单曲循环/手动跳歌/A→B→A）；`verify-03-dual-instance.mjs` 与 01c 合法到期对照全过 |
| B4 播放中取消共享 | P0 | 取消共享后远端已缓冲本地 `blob:` 仍继续播放且无提示 | `CatalogService.setPersonalSharing` 提交后发布 `PlaybackAccessChangedEvent`（保留 403/410 语义不变）；新增 `RoomPlaybackAccessListener`（`AFTER_COMMIT` + `REQUIRES_NEW`）仅向当前在播该录音的房间追加隐私安全事件 `PLAYBACK_ACCESS_CHANGED`（不含用户 ID/票据/流地址）；前端收到后按房间/轮次/曲目校验并调用 `verifyPersonalPlaybackAccess`：明确 401/403 时暂停本机、销毁播放器并释放 Blob、阻断上报与自动切歌；纯网络错误不误停 | 双浏览器 `--live-revoke` 通过（`ticketStatus=403, ownerPaused=true, ownerBanner=true, uploaderPaused=false`）；双节点双浏览器跨节点撤权通过；`step1B4...` 验证跨节点推送、零隐私泄漏、切走后忽略 |
| C3-1 快照异常恢复 | P0 | `catchUpRoom` 单次 `rooms.snapshot` 抛异常中断整批，同房连接永久卡在 `resyncing=true` | `RoomChannel` 逐订阅 `try/catch` 隔离恢复；`RoomSessionSender` 新增 `abortResyncAndIncrementFailure` 清理 `resyncing` 并累计连续失败次数；单轮内以 `failedResyncThisTurn` 避免瞬时烧光重试并让健康端/其他房正常推进；连续 3 轮失败后以 `4008 RESYNC_FAILED` 断开 | `Room06cReviewIT.transientSnapshotFailureMustRecoverOrDisconnectEveryAffectedPeer` H2/PG 全过；新增 `step2C31...` 验证瞬时双端恢复与持续失败 4008 断开且他房不受阻 |
| C1-3 重连中断 | P0 | 重连前 `HTTP HEARTBEAT` 抛异常产生未捕获 rejection，自动重连链永久中断 | `wsReconnectPolicy` 统一 `handleReconnectFailure`（`network`/`invalid_response`/`connect_error`/`snapshot_timeout`）、快照看门狗与 `attemptGeneration` 代次校验；`useRoomWebSocket` 捕获构造异常；`useRoomPage` 重连与周期心跳全链路捕获异常并校验当前房间与代次，仅在有效 `NEW_STATUS` 后清零计数 | `verify-browser.ps1` **PASS 06c（exit=0）**：4008 623ms 恢复，随后单次心跳失败自动重连至 `opened=3`、曲目追平 `index=2`、`rejected=[]`、`banner=[]`；`test-ws-reconnect-policy.mjs` 全过 |
| C3-2 删房与重同步交错 | P1 | `DELETE_ROOM` 广播 `closeAll` 时跳过正在 `resyncing` 的连接并直接删索引，导致旧连接永久残留 | `RoomChannel.applyPageLocked` 在 `row.closeAll()` 分支显式摘除并关闭 `current` 中全部剩余连接（含重同步中连接）并清空 `resyncTargets`；`resyncGappedSubscriber` 在发现订阅已移除时于锁外补闭传输且禁止迟到快照入队 | `Room06cReviewIT.deletionDuringResyncMustCloseTheResyncingPeerToo` H2/PG 全过；新增 `step3C32...` 验证正常端先见 `deleted=true` 后关闭、重同步端无迟到快照且关闭、他房不受影响 |
| C1-1 写超时无响应传输容量恢复 | P1 | 单写线程被忽略 `interrupt()` 与 `close()` 的替身长期占用，健康端无法在 1 秒内发出 | `RoomSessionSender` 增设 `writerPoolLock`、`inFlightTimedOut` 与 `stuckWriterCount`，仅在真实超时且线程未退时按严格有界上限 `base + min(stuck, maxAllowance)` 补偿健康写容量，卡死线程退出即缩容回收；保持原有饱和拒绝语义与零房间锁阻塞 | `Room06cReviewIT.timeoutMustRestoreWriterCapacityEvenIfTransportIgnoresInterruptAndClose` H2/PG 全过；新增 `step3C11...` 验证多次不合作超时不突破线程上限且释放后归零（注：真实容器网络层写超时另见未验证说明） |
| C1-2 关闭执行器满载不丢弃 | P1 | `closeExecutor` `AbortPolicy` 满载后丢弃第 66 个关闭任务并提前清空 `closePending` | `RoomSessionSender` 改用按 `WebSocketSession` 去重、有界（cap ≥ 4096）的 `pendingCloses` 队列与带防丢失唤醒检查的 `drainPendingCloses` 排空循环，仅在 `closeQuietly` 实际完成后清理 `closePending` 与 mailbox | `Room06cReviewIT.saturatedCloserMustNotDropLastClose` H2/PG 66/66 全过；新增 `step3C12...` 验证 80 并发混合关闭零丢弃、mailbox 归零 |
| C2-1 等锁跨超时时钟 | P1 | `RoomService.execute` 在 `lockRoom` 前读取 `nowMs()`，等待行锁跨过离线阈值后使用过期旧时钟 | 将 `memberLifecycle.nowMs()` 移至 `lockRoom(cmd.roomId())` 之后统一获取并传给刷新、清退与回执逻辑 | `Room06cReviewIT.heartbeatWaitingAcrossTimeoutMustUseTheLockedTime` H2/PG 全过；`RoomStaleMemberEvictionTest` 8/8 双库全过 |
| B7 迟到投票代次校验 | P1 | `castVote` 在成员检查与写入间无房间行锁与代次核对，离房清票后迟到写入在重入后复活 | `RecommendationService.castVote` 保留 `catalog.findRecording` 在锁外避免长锁/死锁，进入写事务后执行 `SELECT ... FROM rooms WHERE id = ? FOR UPDATE` 串行复核当前 `room_members.joined_seq` 必须与请求初始代次一致 | `Room06bReviewIT.lateVoteCannotSurviveLeaveAndReentry` H2/PG 全过；新增 `step4B7...` 覆盖主动离房重入、超时清退重入及双实例计票/推荐/DJ 核对 |
| B6 导入任务代次与终态保护 | P1 | `playlist_import_jobs` 未记录发起人代次，且 `completed`/`failed` 重试旧批次将状态退回 `progress` | `schema.sql` 为 `playlist_import_jobs` 新增 `actor_member_generation bigint NOT NULL DEFAULT 0`（含 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` 兼容旧库，旧记录值 0 无法证明代次时拒绝继续写入并取消）；`PlaylistImportService.commitBatchInTx` 优先拦截非 `started`/`progress` 终态零修改短路返回，并核对 `actor.memberGeneration()` | `Room06bReviewIT` 两项导入反例 H2/PG 全过；新增 `step4B6...` 覆盖 `completed`/`failed`/`cancelled` 重试、离房重入与旧库 0 代次拒绝 |
| B5 WS 幂等指纹补全 | P1 | `wsCommandFingerprint` 漏计 `imageUrl` 与 `linkUrl`，且未与 `RoomModels.sanitizeQueueItems` 规范化对齐 | `RoomMediaService.wsCommandFingerprint` 直接对 `RoomModels.sanitizeQueueItems(cmd.items(), 0L)` 的规范化结果做 JSON 序列化入哈希，完整覆盖 9 项业务字段并杜绝分隔符碰撞，保留既有回执逻辑 | `Room06bReviewIT.changedItemLinkIsNotTheSameRequest` H2/PG 全过；新增 `step4B5...` 覆盖 `imageUrl`/`linkUrl` 冲突返回 `E4009`、等价重试复用与异键同曲共存 |

### 夹具与环境说明（透明记录，未弱化业务断言）

1. **`RoomServiceTest.concurrentAutoAdvanceFromSameIndexAdvancesExactlyOnce`**：该 01c 早期夹具在房间保持 `PAUSED` 且从未开播的状态下发送无轮次 `ADVANCE_QUEUE(auto, fromIndex=0)`，与 B3 反例 `Room06bReviewIT.legacyAutoCannotAdvanceNeverStartedPausedTrack` 构成直接输入冲突（修前 06b 依赖 `playEpoch > 1L` 缺陷才使两者同时呈现不同结果）。修复时保持严格 B3 规则不变，为该夹具补齐 `SET_QUEUE_INDEX 0` 开播前置与 `playEpoch` 参数，原有双线程屏障与仅广播 1 次的核心断言完整保留。
2. **`benchmarks/rooms/verify-06b-dual-browser.mjs`（`--empty-refill` 音频摘要探针）**：宿主机运行中的 `IDMan.exe`（Windows WFP 过滤器）会拦截 Chromium 对 `.wav` 发出的无 `Range` 头 `fetch()` 并返回 `HTTP 204`（导致读出空字节 SHA-256），而真实 `<audio>` 请求携带 `Range` 头返回正常 `200/206`。未触碰宿主机进程，仅在该脚本的 http(s) 摘要读取探针补充 `{ headers: { Range: 'bytes=0-' }, cache: 'no-store' }` 并增加 `resp.status === 200 || resp.status === 206` 严格校验，确保真实摘要比对有效。

## 分类验收结果

### 1. Java 套件（H2 与临时 PostgreSQL 16 分列）

| 套件 | 环境 | 通过 / 总数 | 失败 / 错误 / 跳过 | 退出码 | 说明 |
|---|---|---:|---:|---:|---|
| 默认 `clean verify`（原 73 + `RoomJointRepairTest` 14） | H2 | 87 / 87 | 0 / 0 / 0 | 0 | 含 06b 回归 10 项、06c 专项 26 项；不重复累计 |
| `RoomConsistencyAuditIT`（原始 25 项） | H2 | 24 / 25 | 1 / 0 / 0 | 1 | 仅剩已暂缓产品语义差异 `importPermissionAloneCannotGrantManualQueueWrite` |
| `RoomConsistencyAuditIT`（原始 25 项） | 临时 PG 16 | 24 / 25 | 1 / 0 / 0 | 1 | 同上唯一失败项 |
| `Room06bReviewIT` + `Room06bBoundaryIT` | H2 | 15 / 15 | 0 / 0 / 0 | 0 | 修前 H2 为 2/11 与 2/4 |
| `Room06bReviewIT` + `Room06bBoundaryIT` | 临时 PG 16 | 15 / 15 | 0 / 0 / 0 | 0 | 修前 PG 为 2/11 与 2/4 |
| `RoomConsistencyRegressionTest` | 临时 PG 16 | 10 / 10 | 0 / 0 / 0 | 0 | 与默认 H2 重叠，单列 PG 验证 |
| `RoomSlowSocketIsolationTest` + `RoomStaleMemberEvictionTest` + `RoomEventPaginationAndGapRecoveryTest` | 临时 PG 16 | 26 / 26 | 0 / 0 / 0 | 0 | 06c 三组专项（10 + 8 + 8），单列 PG 验证 |
| `RoomJointRepairTest`（本轮新增边界与对照） | 临时 PG 16 | 14 / 14 | 0 / 0 / 0 | 0 | 覆盖步骤 0～4 全部边界与正常对照 |
| `benchmarks/rooms/06c-review/verify-boundary.ps1` | H2 + 临时 PG 16 | H2 6/6 · PG 6/6 | 0 / 0 / 0 | 0 | 修前两库均为 1/6 |

### 2. 前端、契约、播放探针与评测

| 项目 | 命令 | 退出码 | 关键结果 |
|---|---|---:|---|
| 隔离离线前端构建 | `pnpm install --offline --frozen-lockfile --ignore-scripts && pnpm run build` | 0 | `tsc --noEmit` + `vite build`（684 模块）零错误 |
| WS 重连策略可控计时器单测 | `node benchmarks/rooms/test-ws-reconnect-policy.mjs` | 0 | 含 4008/1006 退避、心跳异常/无效响应/建连失败/快照超时、切房取消与手动重试 |
| 01a / 01b 契约 | `run-java.mjs` / `run-java-01b.mjs` | 0 / 0 | 全部通过 |
| 旧版 01c 原始脚本（未修改） | `node benchmarks/rooms/run-java-01c.mjs` | 1 | **保留原始失败**：`contract-01c.mjs:160` 立即发送无轮次 `auto` 切歌被保护窗口拦截 |
| 旧版 01c 合法到期对照（临时副本 +5.2s 等待） | `scratch/step5/5b/run-java-01c-control.mjs` | 0 | 未改仓库源码，合法播放到期后旧客户端全流程通过 |
| 新轮次协议 01c-epoch | `node benchmarks/rooms/run-java-01c-epoch.mjs` | 0 | 带 `playEpoch` 与鉴权会话全过 |
| 02a / 02b / 受控播放探针 | `verify-02a.mjs` / `verify-02b.mjs` / `audit-playback.mjs` | 0 / 0 / 0 | 授权隔离、206 RIFF 流、TIME=200 全过 |
| 04 Agent / 05 群体推荐 / 06 AI DJ | `evals/{agent,recommend,dj}/run-eval.mjs` | 0 / 0 / 0 | 04 规划器全过；05 合成留出集 NDCG@10=0.4612、热缓存 P95=5.68 ms；06 临时 PG 16 双实例 6 类在途拦截通过、切歌 P95 比值 0.999 |

### 3. 真实浏览器（Headless Chromium 隔离上下文）

| 场景 | 命令 / 环境 | 退出码 | 实测结论 |
|---|---|---:|---|
| 06b 双浏览器基础 7 项 | `node benchmarks/rooms/verify-06b-dual-browser.mjs`（单节点 H2） | 0 | 7/7 通过，Agent/DJ 真实个人 Blob 播放、拖动同步、单人失权隔离、恢复跟听、重载一致，WS 零泄漏 |
| 06b 错歌回归 `--empty-refill` | `node benchmarks/rooms/verify-06b-dual-browser.mjs --empty-refill`（单节点 H2） | 0 | 基础 7 项 + `EMPTY_REFILL public/public`（修前为 `removed/removed`） |
| 06b 播放中取消共享 `--live-revoke` | `node benchmarks/rooms/verify-06b-dual-browser.mjs --live-revoke`（单节点 H2） | 0 | 基础 7 项 + `ticketStatus=403, ownerPaused=true, ownerBanner=true, uploaderPaused=false, uploaderTime=[1.304, 4.837]` |
| 06c 慢写恢复与心跳异常重连 | `pwsh -NoProfile -File benchmarks/rooms/06c-review/verify-browser.ps1 -SourceRoot D:\AIdeas\AllCanListen` | 0 | 4008 SEND_TIMEOUT 623 ms 恢复；随后单次心跳网络失败自动重连至 `opened=3`、曲目追平 `index=2`、`rejected=[]`、`banner=[]` |
| 双节点双浏览器 + 旁观房（模拟通知） | 临时 PG 16 + RESP2 模拟通知 + 2 Java 进程 + 3 Chromium 上下文（`Alice@NodeA`, `Bob@NodeB`, `Carol@NodeB` 旁观房） | 0 | 跨节点切歌双播与旁观房隔离通过；跨节点实时取消共享仅停 `Alice@NodeA`；通知中断 UI 补读 344.5 ms、恢复后 140.6 ms；Node B 进程重启自动重连收敛 4,238.6 ms（≤ 10 s） |

### 4. 双实例同步与性能门槛

| 指标 | 环境 | 实测值 | 门槛 | 判定 |
|---|---|---|---|---|
| 跨节点 20 房各 50 次改名 | 临时 PG 16 + **RESP2 模拟通知**（`verify-03-dual-instance.mjs`） | 1000/1000 送达，丢失 0、重复 0、越权 0；P50=14.22 ms、P95=20.30 ms、**P99=34.93 ms**、Max=46.13 ms；断通知补读 234.9 ms、恢复 16.9 ms、节点重启 3,598 ms（健康后 188 ms）、切歌重放 0 | P99 ≤ 500 ms，零丢重越权，故障恢复 ≤ 10 s | 通过（模拟通知） |
| 热缓存群体推荐延迟 | H2（`evals/recommend/run-eval.mjs`） | 100/100 命中，P50=3.05 ms、**P95=5.68 ms**、Max=10.32 ms | P95 ≤ 300 ms | 通过 |
| 同源首播 5 轮交替对比 | 本地回环 2s WAV（`bench-first-play.mjs`） | 5 轮各 12 次，失败 0/120；直链 P95 中位数 100.3 ms vs 受控自建 103.6 ms，**比值 1.033** | 至少 5 轮交替，比值 ≤ 1.20，失败 0 | 通过 |
| 开关 DJ 手动切歌 5 轮交替对比 | 临时 PG 16 双 Java 实例（`evals/dj/run-eval.mjs`） | 5 轮各 20 次，人工丢失 0；DJ 关 P95 中位数 16.09 ms vs DJ 开 16.07 ms，**比值 0.999** | 至少 5 轮交替，比值 ≤ 1.20，丢失 0 | 通过 |

## 仍存在的限制、未验证项与待用户决定事项

1. **真实 Redis 服务（环境阻塞 / 未验证）**：当前 Windows 宿主机无 `redis-server`、Docker 及可用 WSL Linux 发行版。本轮跨节点验证与双节点双浏览器联测均基于本地 RESP2 TCP 模拟服务完成；真实 Redis 单机/集群下的 Lettuce Pub/Sub 断连重连仍待在具备 Redis 的环境补验。
2. **跨主机多机网络与真机（未验证）**：所有浏览器与双进程测试均在同机 `127.0.0.1` 回环地址执行，不代表跨主机公网/弱网、移动真机或生产容器容量。
3. **真实容器网络层不可中断阻塞（局部边界说明）**：`RoomSessionSender` 已在单元测试证明对不合作替身写超时按严格有界上限补偿健康写容量，不无限扩线程、不回退房间命令线程，并在退出后回收；但生产内核 TCP 半开/黑洞场景下的 Tomcat 容器级写超时与连接回收仍需在真实网络压测环境独立验证。
4. **导入权限产品语义差异（待用户决定）**：`RoomConsistencyAuditIT.importPermissionAloneCannotGrantManualQueueWrite`（房主仅开“导入歌单”而关闭“管理队列”时，`APPEND_QUEUE` 兼容历史语义仍放行）按本轮约束未改动，留待产品明确是否拆分。
5. **待 Codex 独立复核**：本轮所有改动停留在主工作区未提交状态，现停止写入，等待 Codex 对代码改动与全部复验命令开展独立复核。

## 复跑命令参考

```powershell
$env:JAVA_HOME = 'C:\Program Files\Microsoft\jdk-21.0.13.103-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

Push-Location backend
.\mvnw.cmd -o -B -ntp clean verify
.\mvnw.cmd -o -B -ntp test "-Dtest=RoomConsistencyAuditIT"
.\mvnw.cmd -o -B -ntp test "-Dtest=Room06bReviewIT,Room06bBoundaryIT"
Pop-Location

foreach ($cls in 'RoomConsistencyAuditIT','Room06bReviewIT','Room06bBoundaryIT','RoomConsistencyRegressionTest','RoomSlowSocketIsolationTest','RoomStaleMemberEvictionTest','RoomEventPaginationAndGapRecoveryTest','RoomJointRepairTest') {
    pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1 -TestClass $cls
}
pwsh -NoProfile -File benchmarks/rooms/06c-review/verify-boundary.ps1 -SourceRoot D:\AIdeas\AllCanListen
pwsh -NoProfile -File benchmarks/rooms/06c-review/verify-browser.ps1 -SourceRoot D:\AIdeas\AllCanListen

node benchmarks/rooms/test-ws-reconnect-policy.mjs
node benchmarks/rooms/verify-06b-dual-browser.mjs
node benchmarks/rooms/verify-06b-dual-browser.mjs --empty-refill
node benchmarks/rooms/verify-06b-dual-browser.mjs --live-revoke
node benchmarks/rooms/verify-03-dual-instance.mjs
node benchmarks/rooms/run-java.mjs
node benchmarks/rooms/run-java-01b.mjs
node benchmarks/rooms/run-java-01c.mjs
node benchmarks/rooms/run-java-01c-epoch.mjs
node benchmarks/catalog/verify-02a.mjs
node benchmarks/catalog/verify-02b.mjs
node benchmarks/rooms/audit-playback.mjs
node evals/agent/run-eval.mjs
node evals/recommend/run-eval.mjs
node evals/dj/run-eval.mjs
node benchmarks/catalog/bench-first-play.mjs
```
