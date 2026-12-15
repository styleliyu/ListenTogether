# 04 有权限边界的音乐 Agent 验收

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。本记录对应 [04 音乐 Agent 计划](../plans/04-music-agent.md) 与 [阶段 04 验收计划](../EXECUTION.md#04-有权限边界的音乐-agent)。所有验证在本地隔离环境完成，未调用外部付费模型密钥，未提交、推送或部署。

## 复跑

```powershell
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
Push-Location backend
try {
    .\mvnw.cmd -B -ntp clean verify
    if ($LASTEXITCODE -ne 0) { throw 'Java build failed' }
} finally {
    Pop-Location
}
& $node22 evals/agent/run-eval.mjs
```

## 架构集成清单

- **React 聊天区集成**：新增 [agentRequest.ts](../../src/services/agentRequest.ts)（SSE 预览流 + 确认/取消接口），更新 [ChatPanel.tsx](../../src/components/room/ChatPanel.tsx)、[RoomPage.tsx](../../src/pages/RoomPage/RoomPage.tsx) 与 [roomPage.css](../../src/pages/RoomPage/roomPage.css)，在原聊天区提供“发给朋友 / AI 助手”切换、SSE 实时进度、内嵌操作预览卡（条目、版本、理由、未知条件、警告、确认/重新预览/取消）与多轮追问（自动携带 `parentPlanId`）。
- **Java Agent 层**：新增 `backend/src/main/java/com/allcanlisten/agent/`（[AgentModels.java](../../backend/src/main/java/com/allcanlisten/agent/AgentModels.java)、[MusicAgentPlanner.java](../../backend/src/main/java/com/allcanlisten/agent/MusicAgentPlanner.java)、[MusicAgentService.java](../../backend/src/main/java/com/allcanlisten/agent/MusicAgentService.java)、[MusicAgentEndpoint.java](../../backend/src/main/java/com/allcanlisten/agent/MusicAgentEndpoint.java)），落地 `agent_action_plans` 与 `agent_telemetry` 表及 SSE `/api/agent/preview/stream`。
- **房间唯一写入边界**：新增 [RoomAgentGateway.java](../../backend/src/main/java/com/allcanlisten/room/RoomAgentGateway.java)，所有确认写入统一在房间行锁事务内重验成员/权限/`expected_queue_version`/播放中条目保护/`room_command_receipts` 防重，并原子追加 `room_events` 复用阶段 03 的 WebSocket + Redis 跨实例广播。

## 验证结果

- **Java 单元测试**：`clean verify`（PID `16740`）**25/25 通过**（其中 [AgentServiceTest.java](../../backend/src/test/java/com/allcanlisten/agent/AgentServiceTest.java) 5 项覆盖多轮追问/排除条件/未知条件标注、队列版本冲突 409 与重预览、撤权 403 与旧计划作废、去重保护播放中条目与不同覆盖来源保留、确认防重/取消/超时降级）。
- **SSE 与固定评测集**（[run-eval.mjs](../../evals/agent/run-eval.mjs)，Java PID `20780` / 端口 `47327`，`mode=local`，真实外部 LLM 标记 `realLlmEvaluated=false` 分开报告）：

```json
{"evalType":"local_deterministic_planner_and_real_room_gateway","realLlmEvaluated":false,"casesTotal":8,"casesPassed":8,"taskSuccessRate":100,"directToolBaselineSafetyPass":"5/8 (missing preview version-conflict, coverage-preserving dedup, & post-preview revoke checks)","violations":{"unauthorized":0,"wrongDelete":0,"falseSuccess":0},"previewOverheadMs":{"samples":21,"p50":7,"p95":14,"max":16,"thresholdP95Ms":500}}
```

  - SSE 流验证：`event:progress` + `event:plan` 正常送达；
  - 8/8 评测用例通过（`100%`），0 越权、0 错删、0 虚报成功；
  - 去除模型等待后的预览路径 P95 开销为 **`14 ms`**（21 样本，P50 `7 ms`、Max `16 ms`，远低于 `≤ 500 ms` 门槛）。
- **前置阶段回归**：01a / 01b / 01c / 02a 全部回归退出 `0`，临时目录与进程已清空。

## 结论边界

- 本次评测验证的是本地结构化规划器 + 真实 `CatalogService` / `RoomAgentGateway` / SSE / 数据库事务链路；`MusicAgentPlanner` 已预留 `app.agent.mode=openai` 环境变量接入外部 OpenAI 兼容模型，待接入外部模型密钥后将真实模型评测结果单独记录。
- 前端代码变更已集成至 `src/`；因本机根目录 `node_modules` 暂未安装（pnpm lockfile 版本差异，按最小侵入原则未动锁文件），待统一构建前端产物时一并执行 `tsc --noEmit && vite build` 校验。
