# AllCanListen 架构与完成度审核

2026-12-14 · Windows x64 · main · 7ed9ba3 加未提交工作区。依据 [PRD](../PRD.md)、[设计](../DESIGN.md)、[执行计划](../EXECUTION.md) 与 [01～06 任务](../plans/) 评估。覆盖本地 Java、React 和原 Node 接口、部署文件，未检查线上运行状况。

**总体判断：技术路线合适，当前实现只部分符合设计。** 建议保留模块化单体、PostgreSQL 房间行锁和事件表、Redis 通知与数据库补读。已有可运行的开发原型。当前会丢已确认的人工点歌，身份、播放与迁移也有阻塞，不能按原交接认定 01～06 全部验收。07 可准备隔离演练，暂不切换。

## 先看一条真实失败

1. 队列为 `[a,b]`，Agent 读到版本 1，完成权限和版本检查。测试在写队列前暂停它。
2. 另一线程手动加入 `manual`，数据库事务提交并返回新事件序号。
3. 恢复 Agent。它先写入旧队列加新歌，再因事件序号重复抛出 `DuplicateKeyException`。从数据库重读为 **`[a,b,ai]`**，已成功的人工点歌消失。
4. 另一次让事件写入直接失败。手动加歌完整回滚，Agent 加歌、DJ 开关和续歌都留下了状态变更。H2 及两次独立 PostgreSQL 实验一致。

关键代码在 [RoomAgentGateway.java](../../backend/src/main/java/com/allcanlisten/room/RoomAgentGateway.java) 的 95–119、317–326、441–461、572–582 行。四个公开方法直接调用同对象的事务方法，当前 Spring 代理没有为这些内部调用开启预期事务。房间行锁无法保护后续整组 SQL。[RoomService](../../backend/src/main/java/com/allcanlisten/room/RoomService.java) 的 422–435 行先删后插整条队列，放大了后果。对照组 [RoomMediaService](../../backend/src/main/java/com/allcanlisten/room/RoomMediaService.java) 的事务入口由另一对象调用。

**修复验收**应同时验证响应、队列内容和版本、事件序号、回执及计划或任务终态。允许两次写入串行成功，也允许旧计划冲突后重新预览。前提是人工操作保留，失败写入没有残留。单看异常或只看最后收到的一条 WS 消息，都会漏掉这次故障。

## 整体架构与阶段完成度

| 阶段 | 有证据支持的能力 | 缺口与结论 |
|---|---|---|
| 01 房间 | HTTP、WS 的 01a/b/c 契约通过，最后席位并发测试通过 | 丢失旧版心跳清退逻辑，旧连接跨重入仍能写，播放轮次缺失。部分完成 |
| 02 曲库 | 票据隔离和 Range 请求可用，导入服务有取消和批次去重逻辑 | Java 导入入口固定报失败，播放票据未接入 React，旧用户身份绑定缺少证明。核心使用路径未通 |
| 03 同步 | 本机双进程改名、权限、聊天、重启与通知中断后的对账通过 | 并非所有写入都能原子产出事件，快照和水位可能不同步，慢连接会阻塞。部分完成 |
| 04 Agent | 本地规划器、预览、确认及常规冲突测试通过 | 确认与取消双成功、回执串用、并发覆盖。真实模型和基线对比未验收 |
| 05 推荐 | 模拟留出集、三成员投撤票与离房、个人反馈隔离用例通过 | 跨实例缓存、投票轮次与 DJ 未统一，React 缺反馈和画像管理调用。部分完成 |
| 06 DJ | 正常竞争仅一实例续歌，延迟期间的六类既有场景通过 | 最后检查到落库间还有竞态，旧租约可改状态，续歌缺可用播放入口。部分完成 |
| 07 交付 | 临时副本前端类型检查与打包通过，发现旧库兼容阻塞 | 旧数据迁移、回滚、容器预算、桌面及手机完整演示、跨主机与真实 Redis 均未在本轮验收 |

### 从用户操作追到基础设施

- **客户端与身份**。[房间请求](../../src/services/request.ts) 和 [Agent 请求](../../src/services/agentRequest.ts) 主要使用本地标识，[DJ 请求](../../src/services/djRecommendRequest.ts) 单独申请会话。房间 HTTP 与 WS 未绑定同一个服务端可验证主体。[SessionService](../../backend/src/main/java/com/allcanlisten/catalog/SessionService.java) 32–54 行凭历史本地标识复用用户，退出后重新签发也返回原用户 ID。Agent 和 DJ 入口允许回退到本地标识。曲库的授权写入和 DJ 测试参数也要与正式环境隔离。未连接真实平台，不能由此推断真实会员权限已泄漏。
- **播放**。[播放器](../../src/hooks/useAudioPlayer.ts) 第 78 行直接使用 `content.audioUrl`，[房间页](../../src/hooks/useRoomPage.ts) 第 128 行遇到空地址返回。实测 Agent 给出的地址直接 GET 返回 **405**，DJ 地址为空。同一录音按 [曲库协议](../../backend/src/main/java/com/allcanlisten/catalog/CatalogEndpoint.java) 先 POST 申请播放，再带本人会话分段 GET，两首均为 **206** 且四字节头为 `RIFF`。需要由客户端按录音 ID 取得本人的播放源，接上授权失效和恢复回调。测试只验证协议与字节，不代表扬声器发声。
- **旧功能兼容**。[Java 入口](../../backend/src/main/java/com/allcanlisten/room/RoomEndpoint.java) 只解析直链，`RoomMediaService:286–292` 直接返回外部导入未启用。原 [React 端点](../../src/services/endpoints.ts) 仍请求旧的上传和校时接口。单独启动 Java 时实测校时 POST 为 **404**。旧上传、平台、播客解析与新曲库需明确适配路线，不能通过让旧 Node 继续独立改房间来补齐。
- **投票到续歌**。[React](../../src/components/room/DjRecommendBar.tsx) 40–43、82–85 行用默认推荐轮次投票。[推荐服务](../../backend/src/main/java/com/allcanlisten/recommend/RecommendationService.java) 1223–1225 行生成 `round-q{queueVersion}`，[DJ](../../backend/src/main/java/com/allcanlisten/agent/AiDjService.java) 124 行使用 `dj-g{generation}-s{slot}`，查票要求轮次相同。静态检查表明默认页面投票不会进入这次 DJ 计分。应由服务端下发同一候选轮次，保留独立的任务防重键。
- **模型边界**。当前是本地规则和可选 HTTP 模型适配器，未采用设计提到的 Spring AI。DJ 走群体排序。可继续使用轻量实现。SSE 入口在返回 emitter 前同步调用预览，[原评测](../../evals/agent/run-eval.mjs) 只检查最终全文有事件，无法证明模型等待时已收到进度。第 207 行的直接工具基线 `5/8` 是固定字符串，不能引用为实测对比。
- **部署与数据**。[工作流](../../.github/workflows/container-deploy.yml) 构建 Web 与 Node，[Compose](../../deploy/compose.yml) 未编排 Java 和 Redis，[网关](../../docker/web-nginx.conf) 把 API 和 WS 都转给旧 API。Java 默认是内存 H2、Redis 关闭。只在新建临时 PG 依次执行 [旧 DDL](../../server/src/db/postgres/schema.sql) 和 [新 DDL](../../backend/src/main/resources/schema.sql)，新脚本第 44 行因 `room_members.joined_seq` 缺失退出 3。两端同名表在房主字段、权限、队列主键等处也不同。须先显式迁移并验证映射及回切。此实验未使用旧用户数据，也没执行生产迁移。

## 截图的 14 项检查

[测试源码](../../backend/src/test/java/com/allcanlisten/room/RoomConsistencyAuditIT.java) 和 [逐项结果及实际断言](2026-12-14-audit-results.json) 可交叉核对。新用例专门挑选边界和反例，多项失败有共同根因。不得用通过比例推算完成百分比。

| 检查项 | 判定 | 证据及处置 |
|---|---|---|
| 模块化单体 | 方向符合，隔离不完整 | Java 单进程按 room、catalog、agent、recommend 分包。Agent 通过房间网关提交，推荐与曲库各自读取成员和会话表，房间也直接清理投票。统一成员和权限查询接口，避免多处重写有效成员定义 |
| 单一写入权威 | 未通过 | 同房可由多进程服务，只要共享同一事务规则。手动、导入、Agent、DJ 目前各自更新队列与版本。已复现 AI 覆盖人工写入，须统一持锁到提交的写入入口 |
| 事务性发件箱与事件分发 | 部分通过 | 手动写失败回滚。Agent、DJ 开关、DJ 续歌的三项回滚失败。导入服务入队成功后补读事件为空，取消只本地广播。使用同事务事件表，提交后发提示，保留丢通知对账 |
| 锁粒度与锁外 I/O | 未通过 | 模型和推荐在房间锁外。RoomChannel 第 57–61、107–123 行在分段锁内发送 WS。暂停一次发送，同房心跳超过 1 秒未返回。改为有界逐连接发送队列，溢出重连并取快照 |
| 并发不变量 | 部分通过 | 14 人房再抢 8 个席位只放进 1 人。15 人满房中 1 人心跳已过 1 小时，另一人心跳后新人仍被拒绝。旧 [Node](../../server/src/roomService.ts) 217、267 行会清退。两次独立点同一录音还可生成相同条目 ID，破坏精确删除 |
| 栅栏令牌与代次 | 部分通过 | 关闭后重开能挡住上一代暂停。同一代租约被 B 接管后，A 的迟到暂停仍生效。RoomAgentGateway 第 586–608 行更新任务未核对受影响行数。所有成功和失败分支都应核对当前任务所有权 |
| 幂等与去重键 | 部分通过 | 四线程同键改名只产生一组事件。ENTER 改昵称复用同键返回成功，WS 同键加歌落两次，第二份计划借第一份回执报成功。补齐规范化参数、计划和操作类型校验，独立请求保留不同条目 ID |
| 读后写竞态 | 未通过 | Agent 取消与确认都成功。DJ 最后读签名后清空偏好，旧候选仍入队。把计划状态转换、相关版本校验及落库放进同一并发控制边界，偏好写入也要参与相应版本或锁协议 |
| 最小权限和隐私 | 未通过 | 退出后凭旧本地标识取得原用户身份。离房后重入，旧 WS 在离房提示送达前仍能写入。会话、成员代次、房间三者需同时核验。另有一项按 R1 严格独立开关判定，详见下文 |
| 故障隔离与降级 | 部分通过 | 模拟通知中断后数据库追平，模型不可用时手动切歌可用。慢 WS 仍阻塞，补读历史离房事件会误关新连接。对关闭控制事件同样检查订阅代次与游标 |
| 缓存一致性与失效 | 未通过严格即时可见性 | 同库两个推荐服务对象，各自独立缓存。A 投票返回 1，B 热读仍是 0。当前为进程内版本及 15 秒 TTL，键不含跨实例投票版本。展示若接受短暂延迟应写明，影响续歌的最终判断需重查 |
| 数据保留和清理 | 有界读取通过，清理缺失 | 两次入房及 60 次带回执改名，快照只给最近 50 条通知，库内仍有 62 条通知、122 条事件和 60 条回执。未找到周期裁剪，fetchAfter 无分页。先补游标过旧时的完整快照恢复，再按保留期裁剪 |
| 架构演化与务实取舍 | 保留单体 | 现阶段主要成本是整队删插、全量事件、热路径跨表查询和锁内网络发送。先做局部更新、索引与可观测性。未见需要微服务、Kafka 或分布式锁的证据 |
| 反例推演 | 已复现 | 切 A→B→A 后第一次 A 的迟到结束报告把新 A 推到 B。快照读取时插入并发提交，旧水位对应的队列从 2 项变成 3 项。应引入播放轮次，并在一致快照内读取队列、历史和事件水位 |

**判定边界**。手动 APPEND_QUEUE 只开导入权限时仍可追加。原 [Node WS](../../server/src/websocket.ts) 和 [React](../../src/hooks/useRoomPage.ts) 第 587 行也允许任一权限。审计按 R1 的独立权限理解，把它作为需确认的产品语义差异。缓存即时可见性也是更严格的验收条件。两项均计入 21 条失败断言，不能都称为新增回归。模拟 WS 的时间只用于确认阻塞关系，无法估计线上发生率。

## 建议修复顺序

1. **阻断数据丢失和身份串用**。抽取独立 Spring 事务服务或使用 TransactionTemplate，在同一提交内完成房间锁、计划状态、版本核对、增量队列写入、回执和事件。提交后才唤醒分发。统一服务端身份与成员代次，旧本地 ID 只用于迁移关联。禁止普通请求配置测试授权和故障开关。
2. **恢复关键用户路径**。修正计划幂等、DJ 旧任务、播放轮次和取消竞态。接通个人播放与失权恢复、导入、投票轮次、旧接口适配。双浏览器实际点歌、切歌、撤权、重连后分别核对音频字节和播放进度。
3. **收紧同步和运行边界**。一致快照、慢连接隔离、缓存版本、心跳清退、历史裁剪与补读。补全旧库迁移、对账与回滚，再测网关、容器内存和手机流程。将已修复的反例纳入默认回归，保留真实 PG 集成测试。

## 本轮实测与复跑

- JDK 21，Node 22.24.0，PostgreSQL 16.14。原 37 项通过。Java 01a/b/c、02a/b、03、04、05、06 脚本均退出 0。临时复制前端源码与锁文件，pnpm 8.15.9 离线冻结安装后 `pnpm run build` 退出 0，未使用项目私有环境文件。
- 03 为本机双 Java + PostgreSQL + RESP2 模拟通知服务。跨实例改名 1,000/1,000，丢失、重复及脚本统计的越权成功均 0。单轮 P99 336.03 ms，停通知约 148.4 ms 追平。只据此判断本轮通过 500 ms 门槛，未作跨版本性能推断。
- 04 本地规则集 8/8，05 三人场景通过，06 两实例只补队一次。手动切歌 5 轮 P95 毫秒数，DJ 关为 15.93、16.31、16.20、15.95、15.86，开为 16.15、16.05、16.43、16.11、15.98。中位数比值约 1.01。旧评测覆盖生成等待期，新反例覆盖最后检查以后的窗口。
- 新增 25 项，H2 和两次独立 PG 均为 4 通过、21 断言失败、0 运行错误、0 跳过。使用真实 Spring 服务和 SQL，Mockito 在指定位置注入失败或暂停，WS 连接为替身，缓存用同库双对象。四项通过为手动回滚、同键并行改名、DJ 跨代暂停拦截和最近 50 条通知读取。
- 审计 IT 显式运行，默认 `clean verify` 不包含它。以下命令分别执行，后四条在本次工作区的退出码依次为 1、1、1、3。播放探针针对当前播放器直取地址的行为，接入个人播放适配后需随实际客户端更新。旧库探针只检查直接套用新 DDL，后续应另验迁移脚本。PG 脚本要求 Windows 上的 PowerShell 7.3+、本机 PostgreSQL 工具，可传 `-PgBin` 指定目录，仅用临时回环库。

```powershell
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
Push-Location backend
try { .\mvnw.cmd -B -ntp clean verify } finally { Pop-Location }
Push-Location backend
try { .\mvnw.cmd -B -ntp '-Dtest=RoomConsistencyAuditIT' test } finally { Pop-Location }
pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1
node benchmarks/rooms/audit-playback.mjs
pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1 -LegacySchema
```

现有脚本使用 Node 22 分别运行 `benchmarks/rooms/{run-java,run-java-01b,run-java-01c,verify-03-dual-instance}.mjs`、`benchmarks/catalog/verify-02{a,b}.mjs` 和 `evals/{agent,recommend,dj}/run-eval.mjs`。未运行真实付费模型、外部平台授权、真实用户反馈或线上压测。
