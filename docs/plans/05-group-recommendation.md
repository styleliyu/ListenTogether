# 05 用户行为与群体推荐

本任务严格遵循 [R5 个人与群体推荐](../PRD.md#r5-个人与群体推荐)、[D5 群体推荐](../DESIGN.md#d5-群体推荐) 与 [阶段 05 验收计划](../EXECUTION.md#05-用户行为与群体推荐)，构建 **行为去重与归属隔离 → 版本化个人偏好与清除防回填 → 房间单人单票可撤回与离房自动排除 → 共同可播硬过滤 + Least-Misery 群体融合 → 本地版本化离线产物与时间切分留出评测** 的完整闭环。

## 架构与写入边界

1. **数据表与写入归属（`schema.sql`）**：
   - `user_feedback_events`：主键 `event_id` 幂等去重；强制校验 `actor_user_id` 与 `source_attribution`，仅 `SELF` 行为参与个人画像；房主跳歌仅计入房主本人（其他成员标为 `OTHER_ACTOR_SKIP`，权重 0），无权播放跳过（`UNPLAYABLE_SKIP`）与自动切歌（`AUTO_ADVANCE`）不计负反馈。
   - `user_preference_profiles`：按 `(user_id, version)` 乐观版本化存储显式偏好、派生权重、`personalization_enabled`、`onboarding_completed` 与清除水位线 `cleared_before_ts`；清除偏好后递增 `version` 并推进水位线，重建画像只扫描水位线之后的事件，旧版本快照无法回填。
   - `room_votes`：唯一主键 `(room_id, round_id, user_id, recording_id)`，单轮单人单候选一票可撤回；成员离房时同步清理选票，且聚合查询实时关联当前活跃 `room_members` 集合作为双重保障。
   - `room_recommendation_exposure`：仅服务端内部留存近几轮选曲对活跃成员的满意度，用于连续多轮 Least-Misery 公平覆盖，不对外接口返回。
2. **Java 推荐服务（`com.allcanlisten.recommend`）**：
   - `OfflineModelRegistry`：加载本地带版本号的离线产物（`recommendation/artifacts/model-v1.json`，含 ItemCF 物品相似度、内容/向量特征与热门先验），内存常驻并支持无文件时自动降级到规则基线。
   - `RecommendationService`：先对当前活跃跟听成员（支持排除暂停跟听成员）求共同可播交集与会话排除条件；无共同候选时直接返回 `NO_COMMON_PLAYABLE` 并建议自建曲库，不编造候选；会话明确要求优先于历史偏好；关闭个性化或冷启动用户仅使用当前需求与非个人热门/多样化候选；融合采用多轮公平加权 + Least-Misery 下界 + 当前活跃成员有效票加成，推荐理由严格限于房间汇总维度，不泄露任何成员身份、历史、投票人或授权细节。
   - `RecommendationEndpoint`：暴露 `/api/recommend/feedback`、`/api/recommend/profile`、`/api/recommend/profile/clear`、`/api/recommend/rooms/{roomId}/votes` 与 `/api/recommend/rooms/{roomId}/candidates`。
3. **离线产物与留出评测（`recommendation/` + `evals/recommend/`）**：
   - `recommendation/train_offline.mjs`：在严格时间切分数据集上本地训练并生成带版本号的离线产物 `recommendation/artifacts/model-v1.json`，对比热门榜单基线、内容相似度、ItemCF、向量召回与 Least-Misery 群体融合。
   - `evals/recommend/run-eval.mjs`：分离报告**离线时间切分模拟留出集**（NDCG@10、多轮最低成员命中率、无留出正例成员单列，标注 `realFeedbackEvaluated: false`）与**真实 Java 后端 3 成员全链路验证 + 热缓存推荐延迟采样**（校验热缓存 P95 `≤ 300 ms`）。

## 范围与验收标准

- 本阶段聚焦后端 `com.allcanlisten.recommend`、`recommendation/` 与 `evals/recommend/`，暂不改动前端 `src/`（投票与推荐交互留待阶段 06 与 AI DJ 统一集成），暂不更新 `docs/INTERVIEW.md`。
- Java 集成单测 `RecommendationServiceTest` 覆盖去重、归属隔离、冷启动/个性化开关/清除防回填、三成员投票/撤票/离房重算、可播交集与无交集提示、多轮 Least-Misery 覆盖与隐私零泄露。
- 保持阶段 01~04 全量回归通过（`./mvnw.cmd -B -ntp clean verify`）。
