# 03 双实例同步（有序事件日志 + Redis 通知 + 故障恢复）

本任务对应 [R3 同步与重连](../PRD.md#r3-同步与重连)、[D3 并发、广播与恢复](../DESIGN.md#d3-并发广播与恢复) 和 [阶段 03](../EXECUTION.md#03-双实例同步)，解决原 Node [双进程改名漏通知缺陷](../evidence/room-rename.md)。

## 核心设计

1. **同房串行提交与有序事件日志**
   - `rooms` 表维护单调 `event_seq`，所有可见状态变更（改名、权限、转让、离房、删房、播控、队列、聊天、导入）在 `SELECT ... FOR UPDATE` 房间行锁内递增 `event_seq` 并写入 `room_events(room_id, seq, event_kind, payload, close_client_id, close_all, created_at)`，状态与事件同事务提交。
   - HTTP 命令支持可选 `requestId`，同事务写入 `room_command_receipts(room_id, actor_id, request_id)`：相同参数重试直接复用原回执不重复产事件，相同 `requestId` 不同参数拒绝返回 `E4009`。
2. **Redis 通知 + 按 `(room_id, seq)` 补读去重**
   - 事务提交后向 Redis Pub/Sub 通道 `allcanlisten:room-events` 发布轻量提示 `roomId:latestSeq`（不含私人凭证或整包状态）。
   - 各实例仅对本地有活跃订阅者的房间按 `(room_id, seq)` 联合主键补读 `seq > minSessionSeq` 的事件，逐连接按 `lastDeliveredSeq` 严格去重与顺序投递；未订阅该房间的旁观房连接与空闲节点零投递。
   - `LEAVE` / `DELETE_ROOM` 产生的 `close_client_id` / `close_all` 随事件跨节点传播，确保连接在另一实例上的旧 WebSocket 同样立即失效关闭。
3. **故障恢复与对账**
   - `FIRST_SEND` 在房间本地门控下登记连接并从同一只读事务取快照与 `event_seq` 水位，发出快照后再补读更高 `seq`，避免漏推或重复，重连直接对齐当前最新状态，不重放历史切歌事件。
   - 定时对账任务仅扫描本进程有活跃 WS 订阅的房间补读缺口：即使 Redis 通道中断，各节点仍在秒级从 PostgreSQL 追平；Redis 恢复后自动切回低延迟推送；单节点重启后客户端重连直接读数据库权威状态恢复。

## 验收项

1. 重放 [双进程改名案例](../evidence/room-rename.md)（A→B 与 B→A 双向），并覆盖跨实例切歌、权限、队列、聊天、离房/删房踢旧连接、第三旁观房零泄漏、跨实例并发抢最后席位不超员、双端并发自动切歌只推进一次。
2. 故障注入：中断 Redis 仍通过 PostgreSQL 对账同步 → 恢复 Redis 恢复推送 → 重启节点 B 后客户端重连 10 秒内恢复一致状态。
3. 性能门槛：双 Java 实例共享 PostgreSQL 16 + Redis，20 个房间各发 50 次改名（共 1,000 次跨实例改名），0 丢失、0 重复、0 越权，发出至远端实际收到的 **P99 ≤ 500 ms**。
