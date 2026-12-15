# 06c 房间运行稳定性验证证据

2026-12-15 · 工作目录 `D:\AIdeas\AllCanListen-06c`（分支 `codex/06c-stability`，独立开发副本，未修改原目录 `D:\AIdeas\AllCanListen`）。  
环境：Windows x64、JDK `21.0.13.1`、PostgreSQL `16`（`D:\Tools\PostgreSQL\bin`，每次独立临时目录与动态端口）、Node `v26.14.0`、pnpm `8.15.9`。本报告仅记录 06c 候选实现自测结果，不宣称与 06b 联合验收通过。

## 1. 修复前后对比（原 25 项 `RoomConsistencyAuditIT`）

未删除、弱化或修改 `RoomConsistencyAuditIT.java` 中任何一条断言；新增 26 项 06c 稳定性用例均在独立测试类中统计，不混入原 25 项。

| 运行维度 | 基线（`refs/snapshots/06c-base`） | 修复后（06c 候选） | 退出码 |
|---|---|---|---|
| H2 显式 `RoomConsistencyAuditIT` | 20 通过 / 5 失败 / 0 错误 / 0 跳过 | **22 通过 / 3 失败 / 0 错误 / 0 跳过** | `1`（预期，因保留 3 项非 06c 失败） |
| 临时 PostgreSQL 16 显式 `RoomConsistencyAuditIT` | 副本未测 | **22 通过 / 3 失败 / 0 错误 / 0 跳过** | `1`（预期，因保留 3 项非 06c 失败） |

### 逐项状态变化

| 用例名 | 归属 | 修复前 | 修复后（H2 & PG 16） |
|---|---|---|---|
| `slowSocketDoesNotBlockNextRoomCommand` | **06c C1** | FAIL（心跳阻塞 > 1s） | **PASS** |
| `staleMembersDoNotOccupyLastSeatAfterHeartbeat` | **06c C2** | FAIL（返回 `R0001`） | **PASS** |
| `snapshotAndEventWatermarkDescribeSameQueue` | 06b 第 6 步 | FAIL | FAIL（未改，留待 06b 集成） |
| `secondRecommendationCacheReflectsCommittedVotes` | 06b 第 7 步 | FAIL | FAIL（未改，留待 06b 集成） |
| `importPermissionAloneCannotGrantManualQueueWrite` | 产品语义待定 | FAIL | FAIL（保留旧行为） |
| 其余 20 项原通过用例 | 原有 + 06b 1–5 | PASS | **20/20 PASS（零回退）** |

## 2. 新增 06c 稳定性测试结果（独立统计）

| 测试类 / 脚本 | 覆盖范围 | H2 结果 | 临时 PG 16 结果 | 退出码 |
|---|---|---|---|---|
| `RoomSlowSocketIsolationTest`（10 项） | C1：慢连接隔离 + 正常端接收 + 旁观房零投递；单连接条数/字节溢出；合法大快照（300 条队列）；全局积压上限；永久阻塞写超时回收资源与释放工作线程；多慢连接不饿死正常端；执行器饱和绝不回落命令线程同步写；重复提示不重排且失败不推进 `deliveredSeq`；离房重入丢弃旧队列且不关新连接；删房正常端先收通知后关闭/慢端强制关闭 | **10/10 PASS** | **10/10 PASS** | `0` |
| `RoomStaleMemberEvictionTest`（8 项） | C2：可控时钟验证阈值前（`T-1ms` 无事件）/恰好到期（`T` 清退）/超时后（`T+1ms`）；满房先返 `R0001`、心跳清退后双实例事务争抢唯一空位仅成功 1 次；多人同时过期逐个关闭全部旧连接且临时房主一次顺延；常驻房主超时清退后保留归属且旧关闭事件不关重入新连接；旧票删除 + DJ 在途 `MEMBERS_CHANGED` 拒绝 + 房主清退停用 DJ；续期与清退两种顺序与并发锁串行化；事件写入失败全量原子回滚（成员/房主/票/DJ/版本/通知/事件） | **8/8 PASS** | **8/8 PASS** | `0` |
| `RoomEventPaginationAndGapRecoveryTest`（8 项） | C3：每页 2 条/积压 5 条跨页关闭事件 + 重复提示 + 单次读取上限验证；分页期间并发追加零漏序零重放无误报缺口；第二活跃房间无需等待第一房间长积压清空；缺首段恢复当前队列/权限/播放轮次/进度且健康同伴不触发冗余快照；缺中段先交连续前缀再快照恢复；空页高水位触发快照恢复；离房关闭事件缺失/重入旧代次/登出会话均不发快照直接关闭；断档恢复先隔离并清空旧待发队列防止迟到帧覆盖新快照 | **8/8 PASS** | **8/8 PASS** | `0` |
| `benchmarks/rooms/test-ws-reconnect-policy.mjs` | C1 前端策略：`4008`/`1006`/`1013` 可重试有限退避；区分主动离房/删房/身份失效 `1008`/正常关闭 `1000`；取消旧定时器；快照恢复清零计数；退避耗尽转手动重连提示 | Node 26 PASS | — | `0` |

## 3. 全量构建、真实进程与前端构建回归

| 验证项 | 类型 | 关键结果 | 退出码 |
|---|---|---|---|
| `.\mvnw.cmd -o -B -ntp clean verify` | H2 全量默认回归 + 打包 `rooms.jar` | **70/70 PASS**（原 37 + 06b 回归 7 + 新增 06c 26），0 失败、0 错误、0 跳过 | `0` |
| `node benchmarks/rooms/run-java.mjs` | 真实单进程 Java（H2）01a 契约 | `PASS 01a Java` | `0` |
| `node benchmarks/rooms/run-java-01b.mjs` | 真实单进程 Java（H2）01b 生命周期与旧连接关闭 | `STALE_LEAVE active_close=true leaked_broadcast=false`、`STALE_DELETE active_close=true`、`PASS 01b Java` | `0` |
| `node benchmarks/rooms/verify-03-dual-instance.mjs` | 真实双进程 Java + 临时 PG 16 + RESP2 模拟通知服务 | 跨实例双向改名/媒体/权限/聊天/旧连接关闭/容量竞态/自动切歌去重/断通知恢复/节点重启全部通过；**20 房 × 50 改名共 1,000/1,000 送达，丢失=0，重复=0，越权=0，P50=31.12 ms，P95=64.90 ms，P99=86.86 ms（≤ 500 ms），Max=103.67 ms** | `0` |
| `node benchmarks/rooms/run-java-01c.mjs` | 真实单进程 Java（H2）01c 旧夹具对照 | `contract-01c.mjs:160` 超时（退出 `1`）。**根因为 06b 基线既有行为**：`RoomMediaService.java`（06c 未改动）在 `playEpoch > 1` 时对无 `playEpoch` 的旧自动切歌启用了 `MIN_LEGACY_AUTO_ADVANCE_MS = 1500`，而旧夹具在 `SET_QUEUE_INDEX` 后立即发送无 `playEpoch` 的 `ADVANCE_QUEUE(auto)`，符合 `06b` 方案第 54 行关于旧夹具对照的说明 | `1`（06b 既有基线差异，非 06c 回退） |
| 临时副本 `pnpm install --frozen-lockfile --offline && pnpm run build` | 前端 `tsc --noEmit` + `vite build` | 684 modules 打包成功，0 TS 错误，4.00s 完成 | `0` |

## 4. 关键复现命令与日志位置

以下命令均在 `D:\AIdeas\AllCanListen-06c`（或 `backend` 子目录）独立执行：

```powershell
# 1. 全量默认构建与 70 项测试
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
Push-Location D:\AIdeas\AllCanListen-06c\backend
.\mvnw.cmd -o -B -ntp clean verify
# verify_exit=0 (70/70)

# 2. H2 显式审计（日志保存至 backend\target\evidence-06c\audit-h2.log）
.\mvnw.cmd -o -B -ntp '-Dtest=RoomConsistencyAuditIT' '-Dspring.datasource.url=jdbc:h2:mem:rooms;MODE=PostgreSQL;DB_CLOSE_DELAY=-1' "-Dapp.catalog.storage-dir=$((Get-Location).Path)\target\audit-media" test
# audit_h2_exit=1 (22/25)
Pop-Location

# 3. 临时 PG 16 显式审计（日志保存至 backend\target\evidence-06c\audit-pg16.log）
pwsh -NoProfile -File benchmarks/rooms/audit-consistency.ps1
# audit_pg_exit=1 (22/25)

# 4. 临时 PG 16 运行全部 26 项新增 06c 测试（日志保存至 backend\target\evidence-06c\stability-06c-pg16.log）
# stability_pg_exit=0 (26/26)

# 5. 前端重连策略单测
node --experimental-strip-types benchmarks/rooms/test-ws-reconnect-policy.mjs
# exit=0
```

## 5. 未验证与外部阻塞项（如实记录）

1. **真实 Redis 服务**：本机未安装 `redis-server` 与 Docker，双进程同步通过 `verify-03-dual-instance.mjs` 内置 RESP2 TCP 模拟代理验证（含真实 Lettuce 客户端断连重连）；真实 Redis 联调留待具备 Redis 环境的联合验收。
2. **双真实浏览器交互验收**：本副本未安装本地 `node_modules`（前端构建通过临时隔离副本完成），双浏览器实机慢网/弱网限速恢复与不补播验证留待 06b+06c 整合后与前端完整联调一起验收。
3. **跨 06b 最终版联合 24/25 验收**：本副本基线不含 06b 第 6 步（`snapshotAndEventWatermarkDescribeSameQueue`）与第 7 步（`secondRecommendationCacheReflectsCommittedVotes`），联合 24/25 目标及 06b 一致快照与 C3 缺口恢复的端到端衔接留待 Codex 整合后复验。
