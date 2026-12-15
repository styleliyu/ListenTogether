# 01b Java 单实例验收

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。保留原有网易云后端、部署脚本、Vite、文档改动及 [01a 契约](../../benchmarks/rooms/contract.mjs)（SHA-256 保持 `D02107295799B193E977E208340795C3BE081F35572B4814BA88D80C53818993` 未改）。本次新增 [01b 实施说明](../plans/01b-room-lifecycle.md)、[01b 契约脚本](../../benchmarks/rooms/contract-01b.mjs)、[Node/Java 启动器](../../benchmarks/rooms/run-java-01b.mjs)，并扩展 `backend/` 房主与成员生命周期能力。

## 复跑

在仓库根目录使用 PowerShell（要求 PATH 中 `java`/`javac` 为 JDK 21，`$node22` 为 Node 22.24.0 可执行文件路径）：

```powershell
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
Push-Location backend
try {
    .\mvnw.cmd -B -ntp clean verify
    if ($LASTEXITCODE -ne 0) { throw 'Java build failed' }
} finally {
    Pop-Location
}
& $node22 benchmarks/rooms/run-node.mjs
& $node22 benchmarks/rooms/run-java.mjs
& $node22 benchmarks/rooms/run-node-01b.mjs
1..3 | ForEach-Object { & $node22 benchmarks/rooms/run-java-01b.mjs }
```

## 失败与修复

| 步骤 | 实际结果 | 处理 |
|---|---|---|
| 改动前首跑 01b 契约（PID `20740`，端口 `60749`） | `bob SET_ROOM_PERMISSIONS` 返回 `E4000`（预期 `E4003`），退出 1 | 扩展 `schema.sql`、`RoomCommand`、`RoomService`、`RoomChannel` 与 `RoomEndpoint` |
| 首次 `clean verify`（PID `5444`） | 7 项测试失败 2 项：测试 helper 误将 `user` 作为 `nickName` 写入；临时房空房首入自动晋升新房主多 1 条 `permission` 通知 | 恢复测试 helper 昵称，分别断言 15 条 `member` 通知与 1 条 `permission` 通知 |
| 修复后 `clean verify`（PID `35384`） | 7 项测试全部通过，退出 0 | 继续跑 01a 回归与 01b 三轮对比验收 |

## 最终结果

- JDK 21.0.13.1 执行 `clean verify` 退出 0。[RoomServiceTest.java](../../backend/src/test/java/com/allcanlisten/room/RoomServiceTest.java) 共 7 项测试全部通过、0 跳过，覆盖 01a 全部回归项 + 权限三开关部分更新与房主转让权翻转 + 临时/常驻房离房差异与多标签旧连接断开 + WS `HEARTBEAT` 查库兜底关闭 + 常驻房删除先广播 `deleted=true` 再断开全房旧连接。
- **01a 回归**：Node 22.24.0（PID `31116` / 端口 `60806`）与 Java（PID `30864` / 端口 `60812`）均退出 0，脱敏事件序列逐行一致。
- **01b 对比与旧连接失效**：Node 基线（PID `36808` / 端口 `60818`）与 Java 连续三轮（PID/端口：`15592/60834`、`32480/60850`、`17832/60866`）均退出 0。场景 A 与场景 B 的 HTTP 返回码序列三轮与 Node 完全一致；场景 C 中 Java 按 D1/R1/R3 全部通过严格断言：

```text
Node: STALE_LEAVE legacy_open=true legacy_hb=true legacy_leaked=true
Node: STALE_DELETE legacy_open=true legacy_hb=true
Java (3/3): STALE_LEAVE active_close=true leaked_broadcast=false
Java (3/3): STALE_DELETE active_close=true
```

## 结论边界

- 已验证：单实例 Java + H2 下的 `TRANSFER_OWNER`、`SET_ROOM_PERMISSIONS`、`LEAVE`（临时房按入房顺序顺延 / 常驻房保留原房主 / 末位离房清空）、`DELETE_ROOM`（仅常驻房房主可删、幂等删除、清空成员与通知历史、删后拒绝全部写读订阅）以及旧 WS 连接主动断开与心跳查库兜底。
- 未覆盖（留待 01c 及后续阶段）：心跳超时自动踢人、播放控制（`SET_PLAYER`）、队列与切歌、聊天与限流、歌单导入、真实浏览器双端联调、PostgreSQL、Redis 与跨进程同步、性能基准。未部署。
