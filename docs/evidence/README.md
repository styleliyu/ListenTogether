# 验收记录与复跑入口

接手从[当前进度](../HANDOFF.md#当前进度)开始。修复顺序见[联合修复计划](../plans/06bc-joint-repair.md)。下表将实施时的自测和之后的独立复核分开，签收结论以独立复核及后续联合复验为准。

## 06b 与 06c

| 阶段 | 独立复核 | 实施材料 |
|---|---|---|
| 初始审计 | [架构审计](2026-12-14-architecture-audit.md) · [逐例数据](2026-12-14-audit-results.json) | [原始 25 项](../../backend/src/test/java/com/allcanlisten/room/RoomConsistencyAuditIT.java) |
| 06b 一致性与播放 | [复核报告](2026-12-15-06b-review.md) · [逐例数据](2026-12-15-06b-results.json) | [原计划](../plans/06b-consistency-and-playback.md) · [七步实施记录](../archive/06b/implementation.md) · [原报告](2026-12-14-06b-acceptance.md) |
| 06c 稳定性及试合并 | [复核报告](2026-12-15-06c-review.md) · [逐例数据](2026-12-15-06c-results.json) | [候选原计划](../archive/06c/06c-room-stability.md) · [候选自测](../archive/06c/06c-stability-results.md) |
| 06b + 06c 联合修复 | [联合验收报告](2026-12-15-06bc-joint-repair.md) · [逐例数据](2026-12-15-06bc-joint-results.json)（待 Codex 独立复核） | [联合修复计划](../plans/06bc-joint-repair.md) · [新增边界回归](../../backend/src/test/java/com/allcanlisten/room/RoomJointRepairTest.java) |

## 按现象复验

- **错歌、曲终、撤销共享**　[06b 命令](2026-12-15-06b-review.md#如何复验)、[播放器边界测试](../../backend/src/test/java/com/allcanlisten/room/Room06bBoundaryIT.java)、[双端回放](../../benchmarks/rooms/verify-06b-dual-browser.mjs)。基础、`--empty-refill`、`--live-revoke` 分别运行。
- **租约、投票、导入、同键重试**　[06b 交错顺序测试](../../backend/src/test/java/com/allcanlisten/room/Room06bReviewIT.java)、[临时 PostgreSQL 入口](../../benchmarks/rooms/audit-consistency.ps1)。
- **慢端、清退、快照恢复**　[06c 命令](2026-12-15-06c-review.md#复跑入口)、[后端反例](../../benchmarks/rooms/06c-review/Room06cReviewIT.java)、[双库脚本](../../benchmarks/rooms/06c-review/verify-boundary.ps1)、[浏览器脚本](../../benchmarks/rooms/06c-review/verify-browser.ps1)。指定包含 06c 发送器的源码目录。
- **跨节点与性能**　[双实例回放](../../benchmarks/rooms/verify-03-dual-instance.mjs)、[首播](../../benchmarks/catalog/bench-first-play.mjs)、[推荐](../../evals/recommend/run-eval.mjs)、[DJ](../../evals/dj/run-eval.mjs)。现有 03 脚本使用 RESP2 模拟服务，真实 Redis 单列。

## 早期阶段

| 实施说明 | 当时的验证记录 |
|---|---|
| [01a 改名与权限](../plans/01a-room-contract.md) | [Node](01a-node.md) · [Java](01a-java.md) |
| [01b 成员生命周期](../plans/01b-room-lifecycle.md) | [Node](01b-node.md) · [Java](01b-java.md) |
| [01c 播放队列和聊天](../plans/01c-playback-queue-chat.md) | [Node](01c-node.md) · [Java](01c-java.md) · [01 阶段汇总](01d-stage01.md) |
| [02 曲库与授权](../plans/02a-catalog-and-auth.md) | [曲库](02a-catalog.md) · [02 阶段汇总](02b-stage02.md) |
| [03 多实例同步](../plans/03-multi-instance-sync.md) | [改名缺陷复现](room-rename.md) · [双实例](03-dual-instance.md) |
| [04 音乐 Agent](../plans/04-music-agent.md) | [预览与执行](04-music-agent.md) |
| [05 群体推荐](../plans/05-group-recommendation.md) | [推荐评测](05-group-recommendation.md) |
| [06 AI DJ](../plans/06-ai-dj.md) | [自动续歌](06-ai-dj.md) |
