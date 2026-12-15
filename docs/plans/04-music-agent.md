# 04 有权限边界的音乐 Agent

本任务严格遵循 [R4 智能点歌与队列操作](../PRD.md#r4-智能点歌与队列操作)、[D4 音乐 Agent](../DESIGN.md#d4-音乐-agent) 与 [阶段 04 验收计划](../EXECUTION.md#04-有权限边界的音乐-agent)，打通 **React 聊天区助手入口与操作预览卡 → Java Agent 受限工具与 SSE 进度 → 房间命令服务统一写边界 → WebSocket / Redis 广播 → 所有客户端队列实时同步** 的完整架构链路。

## 架构与写入边界

1. **只读受限工具（`com.allcanlisten.agent`）**：仅允许调用查曲库、查房间共同可播、查房间队列三个只读查询工具；模型无法直接写库、请求任意 URL 或接触用户令牌。曲名与用户文本均按数据处理。
2. **预览计划持久化（`agent_action_plans`）**：每次点歌/去重均先生成并保存绑定 `(plan_id, room_id, actor, expected_queue_version, item_ids, request_id, expires_at)` 的提案，通过 SSE（`/api/agent/preview/stream`）传递阶段进度与操作卡；WebSocket 只广播已提交的房间状态变更。
3. **单一房间写入权威（`RoomAgentGateway`）**：用户确认后，Agent 将白名单动作委托给 `com.allcanlisten.room` 在房间行锁事务内执行：
   - 重验成员在房状态与对应权限（被撤权或离房即拒绝并作废旧计划）；
   - 核验 `expected_queue_version`（预览期间队列变化返回 `409 QUEUE_VERSION_CONFLICT` 引导重新预览，绝不按旧下标错删）；
   - 保护正在播放的条目（`currentItemId` 不可删）；
   - 按 `room_command_receipts(room_id, actor_id, request_id)` 防重（超时重发或重复确认只生效一次）；
   - 原子写入 `room_queue_items` + `rooms.queue_version` + `room_events` 并触发本地 WS + 阶段 03 Redis 跨实例广播。
4. **模型可插拔与评测隔离**：提供 `MusicAgentModel` 接口，默认本地结构化规则规划器（零密钥可离线复现），支持环境变量启用 OpenAI 兼容外部模型；记录 `agent_telemetry`（模型/提示词版本、候选 ID、工具结果、去敏错误、分段耗时、用量），真实模型与本地工具结果在评测中分开报告。
5. **React 端集成**：在现有 [ChatPanel.tsx](../../src/components/room/ChatPanel.tsx) 复用聊天区增加“发给朋友 / AI 助手”切换，支持多轮追问（携带 `parentPlanId`）、SSE 进度显示与操作预览卡（条目、版本/可播性、保留理由、影响范围、确认/重新预览/取消）。

## 验收标准

- Java 单测覆盖多轮点歌/排除条件/未知条件标注、他人删歌版本冲突、撤权/离房拒绝、去重保护播放中条目及保留覆盖范围不同来源、重复/并发确认防重与超时降级。
- 固定评测集 `evals/agent/run-eval.mjs` 对比直接工具调用基线，报告任务成功率、参数正确率与预览 P95（去除模型等待后 `≤ 500 ms`），0 越权、0 错删、0 虚报成功。
- 保持阶段 01/02/03 全部回归通过。
