# 02a 统一曲库、服务端会话与个人播放授权隔离

本任务对应 [R2 找歌与播放](../PRD.md#r2-找歌与播放)、[D2 音源与播放器](../DESIGN.md#d2-音源与播放器) 和 [阶段 02](../EXECUTION.md#02-可播放曲库与个人授权) 的后端核心部分。所有验证在本地隔离环境完成，不使用真实第三方平台凭据，不连生产库。

## 范围与核心不变量

1. **服务端可验证会话（`user_sessions`）**
   - `POST /api/auth/session`：颁发服务端随机不透明令牌（`Authorization: Bearer <token>`），关联 `userId`（可绑定迁移期 `legacyLocalId`）。
   - `POST /api/auth/logout`：吊销当前会话，立即失效该会话名下全部受控播放票据并清除该用户可撤销的第三方授权记录。
   - 受保护的个人库、平台授权与受控播放入口一律校验服务端会话，拒绝伪造或已吊销令牌（`401`）。

2. **统一曲库与同名异版（`recordings` / `recording_sources`）**
   - 一条录音（`recording_id`）保存 `title`、`artist`、`version_label`（如 `studio` / `live` / `cover`）、`duration_ms`、`isrc`（可选稳定标识），可关联多条不同来源的 `recording_sources`：
     - `self_hosted`：自建演示曲库，必须保存 `license_source`、`verified_at`、`attribution`、`sha256` 与本地存储路径；无第三方账号也能完整播放、拖动（支持 HTTP `Range`）。
     - `personal`：用户上传音频，默认 `shared=false` 绑定 `owner_user_id`；只有所有者显式共享后他人才能播放。
     - `platform`：第三方授权来源，按用户授权状态区分 `FULL`、`PREVIEW_ONLY`、`AUTH_REQUIRED`、`EXPIRED`、`REGION_BLOCKED`、`UNAVAILABLE`、`UNKNOWN`，绝不把试听当整曲。
   - `GET /api/catalog/search?q=...`：区分同名异版，返回匹配证据（`matchBasis`）、版本、时长、来源与本人可播状态（`playableStatus`）。

3. **个人受控播放票据与严格隔离（`playback_tickets`）**
   - `POST /api/catalog/recordings/{recordingId}/playback`：核验当前会话对目标录音的可播来源，签发短期受控票据，返回 `/api/catalog/stream/{ticket}`（仅对本次请求的会话有效，支持 `Range` 拖动）。
   - `GET /api/catalog/stream/{ticket}`：强制核对当前会话 `userId` 与票据绑定者一致、票据未过期且未被吊销；**乙拿甲的票据必须返回 `403`**，过期或退出后返回 `410/401`。
   - 房间状态与广播中仅包含录音标识与公开元数据，绝不包含私人票据、用户令牌或私有文件直链。

4. **房间共同可播性汇总与隐私边界**
   - `POST /api/catalog/rooms/{roomId}/playability`：汇总当前房间成员对指定录音的共同可播结论，分开统计曲库可检索数、本人可完整播放数与房间共同可播数；仅返回 `commonPlayable`、`playableCount`、`blockedCount` 与本人具体原因（`myStatus` / `myReason`），**不公开任何其他成员的会员状态或私有库内容**。

## 外部平台阻塞说明

- 按 [网易云 OpenAPI 进度](netease-openapi-progress.md)，当前 AppID 的 `search/song/get/v2` 返回 `code=300`（应用未授权当前接口）。阶段 02 将真实外部平台播放单列为外部阻塞，通过本地可控授权记录验证平台授权态（`FULL` / `PREVIEW_ONLY` / `EXPIRED` / `REGION_BLOCKED` / `UNAVAILABLE` / 退出撤销）的完整业务边界。

## 验收项

- Java 单元测试覆盖：同名异版搜索区分、跨用户播放票据隔离（乙用甲票据 403）、过期票据拒绝、账号退出吊销会话/票据/平台授权、个人上传默认私有与显式共享切换、房间共同可播汇总不泄露他人隐私。
- 端到端 HTTP 验证脚本 `benchmarks/catalog/verify-02a.mjs` 跑通完整链路（含自建音频 `Range` 拖动、私有上传与跨用户拦截、房间汇总与退出吊销），并保持 01a/01b/01c 全量回归通过。
