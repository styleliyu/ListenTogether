# AllCanListen 文档导航

第一次了解项目，先读[项目总指导](PROJECT.md)。要判断一项功能是否已经可用，查[当前交接](HANDOFF.md)和对应的验证记录。

**继续开发**　[当前进度](HANDOFF.md#当前进度) → [06b 与 06c 联合修复计划](plans/06bc-joint-repair.md) → [验收记录与复跑入口](evidence/README.md)。

GPT 和 Gemini 共用[协作约定](../AGENTS.md)与[通用启动语](HANDOFF.md#通用启动语)。[Gemini 入口](../GEMINI.md)指向相同的文档。换模型时打开同一工作目录，按[当前进度](HANDOFF.md#当前进度)接续。

| 顺序 | 文档 | 回答的问题 | 什么时候更新 |
|---|---|---|---|
| 1 | [PROJECT.md](PROJECT.md) | 为谁做，核心体验是什么，哪些原则长期有效 | 产品方向或系统边界改变 |
| 2 | [PRD.md](PRD.md) | 本轮交付什么，用户如何判断成功 | 需求、体验或验收范围改变 |
| 3 | [DESIGN.md](DESIGN.md) | 状态由谁维护，交互和异常如何处理 | 接口、数据、关键取舍改变 |
| 4 | [EXECUTION.md](EXECUTION.md) | 按什么顺序实现，各阶段怎样过关 | 拆任务、验证或调整依赖 |
| 5 | [当前实施计划](plans/06bc-joint-repair.md) | 如何集成两个目录，复现并修复 13 组问题 | 当前任务细化时 |
| 6 | [HANDOFF.md](HANDOFF.md) | 实际做到哪里，下一次从哪里接 | 暂停、切换对话或完成一段工作 |
| 7 | [INTERVIEW.md](INTERVIEW.md) | 哪些结论可以讲，证据在哪里 | 有新增证据或结论变化 |

用户体验变动先改需求，再同步设计与实施。只调整代码组织时保留原需求。需求确认、技术走查和功能验收分别记录。已完成版本按实际版本号归档，保留证据链接。

## 项目目录

| 目录 | 用途 |
|---|---|
| [src](../src/) · [public](../public/) | React 页面、播放器、房间实时状态与静态资源 |
| [backend](../backend/) · [server](../server/) | Java 21 房间、曲库、Agent 与推荐实现，Node.js 兼容基线及既有平台接入 |
| [benchmarks](../benchmarks/) | 房间契约、双库与双浏览器回放、跨实例及首播性能验证 |
| [evals](../evals/) · [recommendation](../recommendation/) | Agent、推荐、DJ 评测，离线训练与模型产物 |
| [deploy](../deploy/) · [docker](../docker/) | 部署配置、脚本与容器资源 |
| [plans](plans/) · [evidence](evidence/README.md) · [archive](archive/) | 实施计划、验收证据、历史交接与候选副本资料 |

## 按问题查资料

- **当前实现与部署**　[仓库说明](../README.md)、[现有容器发布流程](docker-deployment.md)、[PostgreSQL 迁移说明](postgres-migration.md)。
- **网易云接入**　[接口授权进度](plans/netease-openapi-progress.md)、[扫码登录契约](plans/netease-auth-backend-contract.md)。登录成功、能搜索、能播放和可用于多人房间须分别核对。
- **房间迁移**　[Node 基线](evidence/01a-node.md)、[Java 构建与对照结果](evidence/01a-java.md)。[双进程房名通知缺陷](evidence/room-rename.md)留作阶段 03 回归依据。
- **两轮交付原始材料**　[06b 实施与交接存档](archive/06b/implementation.md)、[06c 原方案](archive/06c/06c-room-stability.md)、[06c 自测](archive/06c/06c-stability-results.md)。这些材料反映当时的实现和自测范围。
- **历史界面探索**　[首页与建房页设计](superpowers/specs/2026-08-10-frontend-home-create-refresh-design.md)、[前端探索记录](plans/2026-08-10-frontend-all-refresh-progress.md)。本轮保留现有播放器。
