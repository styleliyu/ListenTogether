# 06b 与 06c 联合修复计划

2026-12-15 · 目标是让两端听到正确的录音、过期操作无法改变当前房间、短暂故障后连接能恢复或明确提示重试。范围为 **6 组 P0、7 组 P1 和 1 个测试时序问题**。执行状态只在[当前交接](../HANDOFF.md#当前进度)维护。

依据为[需求 R1～R6](../PRD.md)、[设计中的写入边界和 D1～D6](../DESIGN.md)、[执行顺序](../EXECUTION.md)、[06b 原方案](06b-consistency-and-playback.md)和 [06c 原方案](../archive/06c/06c-room-stability.md)。修前事实见 [06b 复核](../evidence/2026-12-15-06b-review.md)、[06c 复核](../evidence/2026-12-15-06c-review.md)和[逐例结果与摘要](../evidence/2026-12-15-06c-results.json)。

## 执行顺序

| 步骤 | 先验证什么 | 允许进入下一步的条件 |
|---|---|---|
| 0 · 试集成和夹具 | 06b 原目录、06c 初始树、06c 候选三方差异 | 20 项增量逐项核对，慢端测试稳定，原审计双库只剩已知差异 |
| 1 · P0 播放与 DJ | B1、B3、B2、B4 | 两端音频正确，曲终只生效一次，租约过期无写入，失去共享只停本机 |
| 2 · P0 恢复 | C3-1、C1-3 | 单次快照或心跳失败不会让连接永久停在恢复中 |
| 3 · P1 关闭与清退 | C3-2、C1-1、C1-2、C2-1 | 删除或超限后有可观察的关闭结果，健康端仍能发送，清退按取锁后的时间判定 |
| 4 · P1 异步写入 | B7、B6、B5 | 离房后旧票和旧批次无法复活，同键异参返回冲突 |
| 5 · 联合签收 | 两库、双端、双节点、性能和兼容对照 | 按下文逐项给出通过、失败、未测与阻塞，保留原始退出码 |

每组先用原实现复现，再补缺失的对照，最后改实现并跑同一组测试。每步通过后更新交接。新失败先隔离到最小改动，保留已通过步骤和其他工作区改动。以下编号沿用两份复核报告，B1～B7 对应 06b 报告的顺序。

## 0 建立联合基线

**先核对输入。** 主目录 `D:\AIdeas\AllCanListen` 为 `main / 7ed9ba3` 加未提交工作。候选 `D:\AIdeas\AllCanListen-06c` 是独立副本，分支尚无提交。以候选的树对象 `c7fdca1be556987458690436627b2b57e913610b` 三方比较。只在本地隔离副本试合并，核实后按文件应用到原目录。

```powershell
$src = 'D:\AIdeas\AllCanListen-06c'
git status --short --branch
git rev-parse HEAD
git worktree list
git -C $src rev-parse refs/snapshots/06c-base
git -C $src diff --name-only refs/snapshots/06c-base
git -C $src ls-files --others --exclude-standard
pwsh -NoProfile -File benchmarks/rooms/06c-review/verify-boundary.ps1 -SourceRoot $src
pwsh -NoProfile -File benchmarks/rooms/06c-review/verify-browser.ps1 -SourceRoot $src
```

两个脚本对原候选预期均退出 1。核对具体失败名和浏览器轨迹，构建失败不算复现。候选有 12 个修改和 10 个未跟踪文件。排除候选交接、自测报告及 Git 元数据，其余按下表处理。若摘要变化，重做对应文件的三方比较。

| 文件数 | 范围 | 集成方法 |
|---|---|---|
| 2 | RoomChannel、RoomService | 按方法合并。保留 06b 的订阅登记和最高水位暂存、可重复读快照、队列读取顺序。接入 06c 分页、异步发送和清退。重复提示按入队游标判断，写成功才推进发送游标 |
| 6 | RoomEventStore、RoomSessionSender、RoomStabilityConfig、RoomMemberLifecycle、RoomCatchUpScheduler、application.properties | 保留事件事务和关闭代次。验证新配置生效，继续使用现有 Spring 注入和测试构造入口 |
| 5 | RoomServiceTest、RoomEventSyncTest、三组 06c 专项 | 只引入确定性完成信号和新增覆盖。保留原断言、原 25 项和全部 06b 测试 |
| 7 | useRoomPage、useRoomWebSocket、wsReconnectPolicy、RoomPage、roomStore、types/index、test-ws-reconnect-policy.mjs | 保留个人播放器和轮次逻辑。逐个核对重连、取消、提示、手动重试及旧连接回调 |

**先移植异步发送依赖，再稳定慢端夹具。** 在 `RoomConsistencyAuditIT.slowSocketDoesNotBlockNextRoomCommand` 订阅后等初始快照发送完成，再对改名帧设置阻塞，等确认进入发送后发起心跳。放行前心跳须在原 1 秒内成功。用隔离的重复测试连续跑 20 次，不能靠延时碰运气。另测首次快照读取期间有远端新事件、重复提示和删房，核对快照后只收到更高序号。

**基线判定。** 默认至少保留原 73 项，含 06b 回归 10 项与 06c 专项 26 项。双库原审计分别连续跑 3 次，每次至少 24/25，仅允许 `importPermissionAloneCannotGrantManualQueueWrite` 这一条已知失败，错误和跳过均为零。修前 06b 追加测试为 2/11 和 2/4，06c 追加为 1/6，分开保存每次 XML。新增通过或失败均追到具体用例。

## 1 播放与 DJ

- **B1 清空再追加。** 先跑 `firstDirectItemAfterEmptyQueueDoesNotInheritRemovedRecording` 和 `--empty-refill`。在 RoomMediaService、RoomAgentGateway、PlaylistImportService 区分无队列的旧播客与已清空的队列。删空时清除播放引用，从空队补首条时同步内容、当前条目、播放轮次与事件。playback.ts 有当前条目时以该条目选源。覆盖手动、Agent、DJ、导入，双端重载后校验新 WAV 的 SHA-256，保留旧播客直链对照。
- **B3 一次曲终。** 用重复队尾、停播后追加再收到旧结束、空队、从未开播和 A→B→A 五种输入检查 RoomMediaService。取下标前处理空队，自动推进核对播放状态、条目和轮次，队尾暂停也要消耗本轮结束。第二次不得增加事件序号。保留正常中段、单曲循环、手动跳歌和旧客户端合法到期的正例。
- **B2 过期 DJ。** 复跑 `expiredWhileWaitingForRoomLockCannotAppend` 和 `expiredWhileWaitingForRoomLockCannotPauseDj`，增加等待成员上下文锁期间到期的对照。在 RoomAgentGateway 保持现有锁序，在最终条件写入时重新判断有效时间、任务 ID、代次、状态与租约。更新未命中时不提交队列或暂停事件。接管者仍能成功一次，人工插歌保留。
- **B4 播放中取消共享。** 先跑 `--live-revoke`。从 CatalogService 的共享变更提交追踪到受影响的当前播放器，核验本人是否仍可播，处理旧异步响应与本地 Blob。失权端暂停并提示，取消待上报的暂停、曲终和自动推进，上传者持续播放。补测跨节点、撤销与切歌交错、恢复跟听和仅网络失败。原 3.5 秒是观测窗口，不据此定义产品时限。

## 2 故障恢复

- **C3-1 快照异常。** 在 RoomChannel 逐订阅处理恢复结果。一次读取失败后，其余订阅仍能处理，失败者继续有限重试或明确断开，清理恢复标志及计数。复跑双订阅失败与无异常对照，追加第二个房间同时更新。分别检查最新水位、可重连状态和实际收到的消息，不能靠关闭全部健康连接通过。
- **C1-3 重连中断。** 在 useRoomPage、useRoomWebSocket 和 wsReconnectPolicy 统一处理心跳异常、无效响应、建连失败与快照未到。每次等待返回后核对当前房间与连接代次。网络错误使用同一有限退避，主动离开、删房、身份失效停止重试。仅收到新连接的有效快照后清零。用可控计时器覆盖耗尽、手动恢复和切房取消。浏览器检查 4008 后直接跟上最新曲目、单次心跳失败后能再次建连、没有业务重放和未捕获异常。

## 3 关闭、资源和清退

- **C3-2 删房与重建交错。** 在访客取到快照后暂停，房主新订阅并删房，再放行。RoomChannel 清理索引前覆盖正在恢复的订阅，迟到快照不得入队。正常端先见删除通知，旧端和新端最终均关闭，其他房间无影响。
- **C1-1 写入超时。** 分开观测 RoomSessionSender 的预算、实际在途写、工作线程和健康端送达。用单写线程、150 ms 超时及忽略中断和关闭的替身复跑，原屏障释放前正常帧须在 1 秒内发出。优先验证传输层写超时与有界隔离，检查重复阻塞时的资源上限。任意不合作的写无法靠线程中断保证终止，保留这条压力反例，另交真实容器验证结果。禁止无限扩线程或将写入转回房间命令线程。
- **C1-2 关闭队列饱和。** 阻塞首个关闭动作，以 1 线程和 64 个排队位置提交 66 次关闭，释放后逐连接验证 66 个不同目标均执行关闭。拒绝路径必须有界，关闭前摘除订阅，锁外处理传输，不能丢弃任务或提前报告完成。再测超时和删房同时发生。
- **C2-1 心跳等待跨过阈值。** 在 RoomService 取得房间行锁后只取一次业务时间，RoomMemberLifecycle 以该时刻刷新本人并判断其他成员。用阈值前 1 ms 等锁、后 1 ms 放锁验证。保留 15 人满房先拒绝新访客、老成员心跳后释放席位、常驻房归属、临时房顺延、旧代次关闭和事务回滚。

## 4 成员代次与异步写入

- **B7 投票。** 复跑 `lateVoteCannotSurviveLeaveAndReentry`。RecommendationService 保留曲库查询在房间锁外，记住请求开始的成员代次，在最终写入事务内按房间串行核验代次与投票轮次。主动离开、超时清退、同人重入分别测试。另一节点核对有效票、推荐与 DJ 排序。
- **B6 导入。** 复跑 `importCannotCrossLeaveAndReentry` 和 `retriedEarlyBatchCannotReopenCompletedImport`。PlaylistImportService 在创建时保存发起人代次，提交时在房间锁内核对该代次与取消版本。仅 started、progress 可继续，completed、failed、cancelled 重试不改计数、队列、事件或去重行。如需新增持久化字段，先写明新旧记录兼容办法，旧任务无法证明代次时不继续写。仅临时库演练，保留事件失败全批回滚测试。
- **B5 WS 幂等。** 复跑 `changedItemLinkIsNotTheSameRequest`。让 RoomMediaService 的指纹与 RoomModels 规范化后的业务字段一致。相同键只改变 linkUrl 或 imageUrl 返回 E4009，等价参数复用原结果，不增加队列或事件。不同键点同一录音允许不同条目。检查已有回执兼容，禁止清空回执后重测。

## 5 联合签收

从集成后的隔离副本运行。[06b 复验命令](../evidence/2026-12-15-06b-review.md#如何复验)覆盖契约、双节点、评测和首播。[06c 复验入口](../evidence/2026-12-15-06c-review.md#复跑入口)的 `-SourceRoot` 改指集成副本，避免复测旧候选。先构建新 JAR 再跑进程脚本。现有 PG 脚本的 TestClass 仅接受四个类，集成时补入三组 06c 专项，再核对实际运行数。新增的 Room06cReviewIT 由独立脚本放入临时副本。发送实现变化时同步核对浏览器测试的阻塞注入点。

| 验收项 | 判定 |
|---|---|
| Java | clean verify 既有 73 项全过，新增项单列。H2、临时 PG 16 各自原 25 项按步骤 0 判定。两库各自 06b 回归 10、06c 专项 26、06b 追加 11+4、06c 追加 6 全过。与默认构建重叠的测试不累计 |
| 前端与契约 | 离线安装、类型检查和构建、重连策略、01a/b、01c-epoch、02a/b、03、04、05、06、播放探针全过。保留旧 01c 原始结果和合法到期对照，旧夹具无轮次立即推进的差异单列 |
| 真实页面 | 06b 双端基础 7 项、错歌、取消共享、06c 慢写及一次心跳失败后恢复。分别核对曲目、音频、进度、提示和实际请求 |
| 双节点 | 两个 Java 进程共用临时 PG，真实 Redis、两浏览器分连不同节点及旁观房。断通知、恢复、重启后 10 秒内状态一致。模拟通知和跨主机结果分别报告 |
| 性能 | 20 房各 50 次改名，远端 P99 ≤ 500 ms，丢失、重复及越权均为零。热推荐 P95 ≤ 300 ms。首播及 DJ 手动切歌各交替至少五轮，P95 比值均 ≤ 1.20，无首播失败或人工点歌丢失 |

**证据与停止条件。** 每组记录输入版本、实际命令、退出码、修前修后状态、对照和剩余风险。每次 Maven 执行后立即保存对应 XML，核对类名和数量。最终将报告与逐例结果放入 [evidence](../evidence/README.md) 并更新交接。出现数据不一致、旧任务写入或资源持续增长，停止该路径，保留现场并修复后再验。只撤回本组差异，不清空工作区、不覆盖已有数据。

**不在本轮内。** 导入权限拆分等待产品决定。安全审查按用户要求跳过。无真实 Redis 或跨节点页面证据时标未验证，完整联合验收保持待定。只用本地隔离环境，不连接生产库、不使用真实音源或付费模型、不提交、推送或部署。阶段 07 的迁移与回滚另行验收。
