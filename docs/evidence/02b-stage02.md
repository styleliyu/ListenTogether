# 02b 阶段 02 收口验收（歌单取消代次 + 房主失权防误报 + 自建曲库首播延迟）

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。本记录补齐 [阶段 02](../EXECUTION.md#02-可播放曲库与个人授权) 的歌单取消防迟到、房主播放授权失效暂停跟听与恢复对齐，以及自建曲库受控入口 vs 直链首播延迟对比。全程本地隔离验证，不连外网音源与生产库，未提交、推送或部署。

## 一、歌单导入取消代次与逐批重验（Java `PlaylistImportService`）

- 新增 `playlist_import_jobs` 与 `playlist_import_entries` 表（[schema.sql](../../backend/src/main/resources/schema.sql)）及 [PlaylistImportService.java](../../backend/src/main/java/com/allcanlisten/room/PlaylistImportService.java)，接入 `/api/playlist-import/cancel`（[RoomEndpoint.java](../../backend/src/main/java/com/allcanlisten/room/RoomEndpoint.java)）。
- 每批入队均在房间行锁事务内重查房间状态、发起人仍在房且具备 `memberCanImportPlaylist` 权限、以及 `cancel_generation` 未变更；重试按 `(job_id, original_position)` 去重，保留原歌单中的合理重复项。
- **验证**：`backend` `./mvnw.cmd -B -ntp clean verify`（PID `32392`）**18/18 通过**，其中 [PlaylistImportTest.java](../../backend/src/test/java/com/allcanlisten/room/PlaylistImportTest.java) 3 项验证了取消后迟到批次 0 入队、重试幂等保留原重复项、以及中途撤权立即中止后续批次。

## 二、房主失权暂停跟听与恢复对齐（React `followSyncGuard` + `useRoomPage`）

- 新增 [followSyncGuard.ts](../../src/hooks/followSyncGuard.ts) 并集成到 [useRoomPage.ts](../../src/hooks/useRoomPage.ts)：
  - 播放授权失效（包括房主本人）先置 `followingPaused = true` 并递增 `authGeneration`，取消待发 `timeoutCollectRef` 上报，再暂停本机播放器；阻止 `pause` 与迟到 `ended` 回调向房间发出 `SET_PLAYER` 或自动 `ADVANCE_QUEUE`；
  - 恢复跟听时绑定 `(authGeneration, trackKey)`，若授权在途期间其他成员已切歌，则丢弃旧曲目迟到授权响应，直接对齐房间最新曲目与进度。
- **验证**：[verify-02b.mjs](../../benchmarks/catalog/verify-02b.mjs)（Java PID `19608` / 端口 `45754`）直接导入 `src/hooks/followSyncGuard.ts` 对接真实 Java 房间，实测通过：
  - `OWNER_AUTH_LOSS member_still_playing=t1 room_disturbed=false`
  - `OWNER_RESUME stale_t1_discarded=true aligned_to=t2`

## 三、自建曲库受控入口 vs 直链首播延迟对照（真实 Chromium `<audio>`）

- **环境**：单实例 Java `rooms.jar`（`127.0.0.1:18090`，PID `23928`，隔离 H2）+ 同机静态直链服务（`127.0.0.1:18091`，提供完全相同的 3 首 CC0 演示 WAV 音频），Playwright Chromium 预热后交替跑 5 轮，每轮各 12 次完整加载至 `<audio>` `canplay` 并校验 `duration > 1.5` 与 `currentTime = 1.0` 拖动（共 120 次播放）。

### 原始逐轮数据（可直接重算）

| 轮次 | 顺序 | 模式 | 次数 | 失败数 | P50 (ms) | P95 (ms) | Max (ms) |
|---|---|---|---:|---:|---:|---:|---:|
| 1 | 先 | direct（直链） | 12 | 0 | 25.8 | 36.9 | 36.9 |
| 1 | 后 | controlled（受控票据流） | 12 | 0 | 26.0 | 30.6 | 30.6 |
| 2 | 先 | controlled | 12 | 0 | 24.9 | 27.0 | 27.0 |
| 2 | 后 | direct | 12 | 0 | 23.8 | 30.7 | 30.7 |
| 3 | 先 | direct | 12 | 0 | 23.7 | 24.7 | 24.7 |
| 3 | 后 | controlled | 12 | 0 | 24.7 | 27.2 | 27.2 |
| 4 | 先 | controlled | 12 | 0 | 25.8 | 28.7 | 28.7 |
| 4 | 后 | direct | 12 | 0 | 23.1 | 24.0 | 24.0 |
| 5 | 先 | direct | 12 | 0 | 23.9 | 25.1 | 25.1 |
| 5 | 后 | controlled | 12 | 0 | 25.1 | 26.9 | 26.9 |

### 汇总结论

- **首播失败数**：`0 / 120`（满足 0 失败门槛）。
- **直链基线 P95 中位数**：`25.1 ms`（范围 `24.0–36.9 ms`）。
- **自建曲库受控入口 P95 中位数**：`27.2 ms`（范围 `26.9–30.6 ms`）。
- **P95 增幅**：`+8.4%`（远低于 `≤ 20%` 验收上限）。

## 结论边界与外部阻塞

- **阶段 02 核心闭环已验收**：统一录音/来源/个人播放票据隔离（02a）、歌单取消代次防迟到、房主失权暂停跟听与恢复对齐、自建曲库完整播放/拖动与延迟对比（02b）均已通过。
- **外部平台阻塞单列**：网易云 OpenAPI `search/song/get/v2` 因 AppID 未获接口授权返回 `code=300`，真实第三方平台播放仍保持阻塞状态，不冒充通过；待平台授权开通后可零侵入接入 `CatalogService` 的 `platform` 来源通道。
