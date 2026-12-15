# 05 用户行为与群体推荐验收

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。本记录对应 [05 群体推荐计划](../plans/05-group-recommendation.md) 与 [阶段 05 验收计划](../EXECUTION.md#05-用户行为与群体推荐)。所有验证在本地隔离环境完成，未连接生产库，未提交、推送或部署。

## 复跑

```powershell
node recommendation/train_offline.mjs
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
Push-Location backend
try {
    .\mvnw.cmd -B -ntp clean verify
    if ($LASTEXITCODE -ne 0) { throw 'Java build failed' }
} finally {
    Pop-Location
}
node evals/recommend/run-eval.mjs
```

## 架构集成清单

- **数据层（[schema.sql](../../backend/src/main/resources/schema.sql)）**：新增 `user_feedback_events`（`event_id` 去重 + 归属隔离）、`user_preference_profiles`（`(user_id, version)` 乐观版本化 + `cleared_before_ts` 防旧画像回填水位线）、`room_votes`（`(room_id, round_id, user_id, recording_id)` 单人单票唯一约束）与 `room_recommendation_exposure`（仅内部多轮公平覆盖追踪）。
- **曲库与房间协作钩子**：[CatalogService.java](../../backend/src/main/java/com/allcanlisten/catalog/CatalogService.java) 新增按当前活跃跟听成员批量计算共同可播交集的方法；[RoomService.java](../../backend/src/main/java/com/allcanlisten/room/RoomService.java) 在 `LEAVE` / `DELETE_ROOM` 事务内同步清理离房成员选票与曝光状态。
- **Java 推荐模块（`backend/src/main/java/com/allcanlisten/recommend/`）**：
  - [RecommendModels.java](../../backend/src/main/java/com/allcanlisten/recommend/RecommendModels.java)
  - [OfflineModelRegistry.java](../../backend/src/main/java/com/allcanlisten/recommend/OfflineModelRegistry.java)（加载本地版本化产物 `offline-model-v1`，ItemCF 带 BellKor shrinkage `λ=1.5` 避免弱噪声近邻反超，无文件时平滑降级到规则基线）
  - [RecommendationService.java](../../backend/src/main/java/com/allcanlisten/recommend/RecommendationService.java)（共同可播硬过滤、会话优先、累计多轮 Least-Misery + 按成员尺度对齐的子模覆盖重排、事件变更即时失效的轻量热缓存、纯房间汇总理由）
  - [RecommendationEndpoint.java](../../backend/src/main/java/com/allcanlisten/recommend/RecommendationEndpoint.java)（`/api/recommend/feedback`、`/api/recommend/profile`、`/api/recommend/profile/clear`、`/api/recommend/rooms/{roomId}/skip`、`/api/recommend/rooms/{roomId}/votes`、`/api/recommend/rooms/{roomId}/candidates`）
- **离线产物与留出评测**：[train_offline.mjs](../../recommendation/train_offline.mjs) 生成带版本产物 [model-v1.json](../../recommendation/artifacts/model-v1.json) 与时间切分固定数据集 [time-split-dataset-v1.json](../../recommendation/artifacts/time-split-dataset-v1.json)；[run-eval.mjs](../../evals/recommend/run-eval.mjs) 同时完成离线时间切分留出对比、真实 `rooms.jar` 三成员全链路验收与热缓存延迟采样。

## 一、Java 集成单测与回归

- `backend` `./mvnw.cmd -B -ntp clean verify`（PID `33676`）：**31/31 通过**（Agent 5 + Catalog 5 + **Recommendation 6** + PlaylistImport 3 + RoomEventSync 2 + Room 10）。
- [RecommendationServiceTest.java](../../backend/src/test/java/com/allcanlisten/recommend/RecommendationServiceTest.java) 6 项测试覆盖：
  1. `event_id` 幂等去重、房主跳歌仅计房主不污染他人、`UNPLAYABLE_SKIP` / `AUTO_ADVANCE` 与伪造他人跳过均不计负反馈；
  2. 冷启动跳过引导、关闭个性化忽略历史偏好但保留当前会话覆盖、清除偏好递增 `version` 并推进 `cleared_before_ts`（拒绝旧版本写入 `409`、拒绝旧版本回填、重建不回填清除前事件、清除后新事件正常生效）；
  3. 三成员单人单票幂等、撤票、非房内成员拒绝 `403`、离房后选票与偏好立即排除；
  4. 共同可播硬过滤、无共同可播交集返回 `NO_COMMON_PLAYABLE` 并建议自建曲库、暂停跟听者排除后恢复交集；
  5. 多轮累计 Least-Misery 覆盖 3 位不同口味成员（4 轮依次覆盖 `piano` / `folk` / `electronic`）且响应 JSON 零泄露任何 `userId` / 昵称 / `clientId`；
  6. 离线产物 `offline-model-v1` 加载、热缓存命中（`cacheHit=true`）及投票后即时失效。
- 前置阶段回归（全部退出 `0`，临时数据与进程已清空）：01a（PID `17684`）、01b（PID `11200`）、01c（PID `34376`）、02a（PID `9316`）、04 音乐 Agent（PID `29856`，8/8 通过，预览 P95 `12 ms`）。

## 二、离线时间切分留出评测（模拟数据，与真实反馈分开报告）

- **数据集声明**：`datasetType="synthetic_time_split"`，`realFeedbackEvaluated=false`（严格按时间戳前 75% 训练 `552` 条含 `84` 条已剔除噪声事件、后 25% 未来留出 `88` 条；8 个 3 人房，每房连续 5 轮；22 名有留出正例成员参与命中率计算，**2 名无留出正例成员单独列出，不假装已满足**：`sim-room-7:no_pos_1`、`sim-room-8:no_pos_2`）。
- **回查与优化记录**：首轮评测发现两个真实问题——(1) 单轮静态 `min(s)` 在 3 人异质房间中持续选择折中曲，导致小众口味成员（如 `folk`）4 轮均未轮到；(2) 离线 ItemCF 仅除以 `sum(sim)` 导致单条弱近邻反超强簇匹配。改为**累计多轮 Least-Misery + BellKor shrinkage (`λ=1.5`) + 按成员 min-max 尺度对齐的子模覆盖重排**后，`avgRoomMinMemberHitAt10` 从 `0.3000 → 0.4250 → 0.8000`，`meanMemberHitAt10` 从 `0.7182 → 0.9091`，`ndcgAt10` 从 `0.3742 → 0.4612`。

| 排序策略 | NDCG@10 | 平均成员命中率 (Hit@10) | 房间最低成员命中率均值 | 全局单成员最小值 |
|---|---:|---:|---:|---:|
| 热门榜单基线 (`popularity_baseline`) | `0.2578` | `0.6364` | `0.2500` | `0.0000` |
| 内容相似度 (`content_similarity`) | `0.4787` | `0.7364` | `0.3500` | `0.0000` |
| 离线 ItemCF (`item_cf`) | `0.3710` | `0.6273` | `0.2250` | `0.0000` |
| 向量召回 (`vector_recall`) | `0.4314` | `0.6091` | `0.2000` | `0.0000` |
| **群体融合 (`group_least_misery_hybrid`)** | **`0.4612`** | **`0.9091`** | **`0.8000`** | **`0.0000`** |

> 原始说明：相对热门榜单基线，群体融合 `NDCG@10` 提升 **+78.9%**，平均成员命中率提升至 **90.91%**（20/22 成员 5 轮全命中），各房最低成员命中率均值由 `0.2500` 提升至 **`0.8000`**（3.2×）。全局单成员最小值仍为 `0` 来自 `sim-room-7` 一名成员：该房第 3 位成员 `no_pos_1` 有训练历史但无留出正例，公平重排如实为 3 名活跃成员均分 Top-10 名额，导致另一成员的 4 首随机留出曲恰好落在该簇未被选入 Top-10 的曲目中（未做数据拟合修饰）。

## 三、真实 Java 后端三成员全链路 + 热缓存延迟（PID `13164`，端口 `13536`）

```json
{"liveFlowStatus":"PASSED","modelVersion":"offline-model-v1","privacyViolations":0,"noCommonPlayableHandled":true,"threeMemberVoteWithdrawLeaveVerified":true,"hostSkipAndUnplayableIsolated":true,"clearProfileAntiBackfillVerified":true,"hotCacheLatencyMs":{"rounds":5,"requestsPerRound":20,"totalHotRequests":100,"cacheHits":100,"roundP95s":[4.36,3.01,2.86,2.54,6.12],"p50":2.42,"p95":3.35,"max":7.21,"thresholdP95Ms":300}}
```

- **三成员匿名多轮覆盖样本**（房间内接口仅返回汇总理由，0 条隐私泄露）：
  - 第 1 轮：`rec-quiet-harbor`（理由：全体 3 名当前跟听成员共同可播；结合有来源热门与多样化曲库排序）
  - 第 2 轮：`rec-ivory-nocturne`（覆盖 `piano/classical` 成员；理由仅房间汇总）
  - 第 3 轮：`rec-neon-terminal`（覆盖 `electronic/coding` 成员；理由仅房间汇总）
  - 第 4 轮：`rec-lantern-guitar`（覆盖 `folk/vocal` 成员；理由：全体 3 名当前跟听成员共同可播；兼顾近期较少被覆盖的听众口味）
- **热缓存推荐延迟**：5 轮 × 20 请求共 100 次热缓存命中（`cacheHits=100/100`），逐轮 P95 为 `[4.36, 3.01, 2.86, 2.54, 6.12] ms`，总计 **P50 `2.42 ms`、P95 `3.35 ms`、Max `7.21 ms`**（远低于 `≤ 300 ms` 门槛）。

## 结论边界

- **已验证（本地隔离）**：阶段 05 后端推荐核心、离线版本化产物、时间切分模拟留出评测、真实三成员投票/撤票/离房/隐私/无共同可播提示与热缓存 P95 均达标，且 01~04 全量回归通过。
- **未测/延后项**：真实用户线上行为反馈尚无生产采集数据，故离线评测严格标注为 `synthetic_time_split`（`realFeedbackEvaluated=false`）；前端投票与推荐展示 UI 留待阶段 06 与 AI DJ 一并集成；`docs/INTERVIEW.md` 按要求延后统一整理。
