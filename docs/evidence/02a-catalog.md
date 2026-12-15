# 02a 统一曲库、服务端会话与个人播放授权隔离验收

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。本记录覆盖 [02a 计划](../plans/02a-catalog-and-auth.md) 的服务端会话、自建曲库、同名异版搜索、个人库上传与共享切换、短期受控播放票据、跨用户隔离、账号退出吊销及房间共同可播隐私汇总。全程隔离本地验证，不使用真实平台凭据，未提交、推送或部署。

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
& $node22 benchmarks/catalog/verify-02a.mjs
& $node22 benchmarks/rooms/run-java.mjs
& $node22 benchmarks/rooms/run-java-01b.mjs
& $node22 benchmarks/rooms/run-java-01c.mjs
```

## 结果

- **Java 单元测试**：`clean verify`（PID `6840`）退出 `0`，**15/15 通过**（[CatalogServiceTest.java](../../backend/src/test/java/com/allcanlisten/catalog/CatalogServiceTest.java) 5/5 + [RoomServiceTest.java](../../backend/src/test/java/com/allcanlisten/room/RoomServiceTest.java) 10/10）。
- **02a 端到端 HTTP 验证**（[verify-02a.mjs](../../benchmarks/catalog/verify-02a.mjs)，Java PID `17964` / 端口 `13616` / 隔离 H2 + 临时目录）：退出 `0`，临时存储与进程已清理：
  - 未登录访问受控播放返回 `401`；
  - 同名异版搜索（`Midnight Rain`）返回 `studio` 与 `live` 两版、`ambiguousVersions=true`、CC0 许可元数据；自建音频支持 `200` 完整流与 `Range: bytes=0-43` `206 Partial Content` 拖动；
  - 个人上传默认私有，乙搜索不到且申票返回 `403`；**乙持甲的播放票据拉流返回 `403`**；
  - 仅上传者可切换共享，关闭共享后乙已有票据立即失效（`403`）；
  - 房间共同可播汇总（`/api/catalog/rooms/{roomId}/playability`）分开返回 `searchableCount=3`、`myPlayableCount=1`、`roomCommonPlayableCount=1`，且响应中不含任何其他成员身份或私有归属信息；
  - 退出登录（`/api/auth/logout`）立即吊销会话、受控播放票据与第三方授权记录（后续请求返回 `401`）。
- **阶段 01 回归**：01a（PID `22888`）、01b（PID `18888`）、01c（PID `2852`）全部退出 `0`。

## 结论边界与外部阻塞

- **已通过**：服务端会话与退出吊销、自建曲库、同名异版区分、个人上传默认私有与共享切换、受控播放票据跨用户/过期/实时权限隔离、房间共同可播隐私汇总、本地可控平台授权态（`FULL` / `PREVIEW_ONLY` / `AUTH_REQUIRED` / `EXPIRED` / `REGION_BLOCKED` / `UNAVAILABLE`）。
- **外部阻塞**：按 [网易云 OpenAPI 进度](../plans/netease-openapi-progress.md)，当前 AppID 调用 `search/song/get/v2` 返回 `code=300`（应用未授权当前接口），真实外部平台播放暂标阻塞，不以离线测试冒充真实平台播放。
- **未覆盖（留待 02b）**：歌单分批导入取消代次防迟到、房主授权失效本地暂停跟听与恢复对齐（不误发 `SET_PLAYER` / 自动 `ADVANCE_QUEUE`）、以及自建曲库首播延迟与直链对照基准。
