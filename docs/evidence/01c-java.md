# 01c Java 单实例验收

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。保持 [01a 契约](../../benchmarks/rooms/contract.mjs) 与 [01b 契约](../../benchmarks/rooms/contract-01b.mjs) 未改。新增 [01c 实施说明](../plans/01c-playback-queue-chat.md)、[01c 契约脚本](../../benchmarks/rooms/contract-01c.mjs)、[Java 启动器](../../benchmarks/rooms/run-java-01c.mjs)，在 `backend/` 新增 [RoomModels.java](../../backend/src/main/java/com/allcanlisten/room/RoomModels.java) 与 [RoomMediaService.java](../../backend/src/main/java/com/allcanlisten/room/RoomMediaService.java)，并扩展 `schema.sql`、`RoomCommand`、`RoomService`、`RoomChannel` 与 `RoomServiceTest`。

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
& $node22 benchmarks/rooms/run-java.mjs
& $node22 benchmarks/rooms/run-java-01b.mjs
& $node22 benchmarks/rooms/run-node-01c.mjs
1..3 | ForEach-Object { & $node22 benchmarks/rooms/run-java-01c.mjs }
```

## 失败与修复

| 步骤 | 实际结果 | 处理 |
|---|---|---|
| 改动前首跑 01c 契约（PID `22668`，端口 `60740`） | `CREATE` 响应缺少 `queue` 字段导致契约失败，退出 1 | 增加 `room_queue_items` / `room_chat_messages` 表与播放/队列/聊天 WS 服务 |
| 实现后首跑 `clean verify` 与 01a/01b/01c | 10/10 单元测试通过，01a/01b/01c 全部一次通过，退出 0 | 连续跑满 3 轮 01c 与 Node 基线比对确认无漂移 |

## 最终结果

- JDK 21.0.13.1 执行 `clean verify`（PID `16536`）退出 `0`：[RoomServiceTest.java](../../backend/src/test/java/com/allcanlisten/room/RoomServiceTest.java) 共 10 项测试全部通过、0 跳过，新增覆盖并发双端 `ADVANCE_QUEUE(auto)` 仅推进一次、权限三开关拦截不改库不写通知、聊天 5 条/10s 限流及 `DELETE_ROOM` 清空聊天与队列记录。
- **01a & 01b 回归**：Java 01a（PID `34684` / 端口 `33874`）与 Java 01b（PID `16880` / 端口 `33880`）均退出 `0`。
- **01c 对比**：Node 22.24.0 基线（PID `31228` / 端口 `33896`）与 Java 连续三轮（PID/端口：`13308/33902`、`21188/33908`、`6808/33914`）均退出 `0`，三轮输出与 Node 逐行一致。

## 结论边界

- 已验证：单实例 Java + H2 下的初始队列、`SET_PLAYER`（含倍速/进度/防抖/切歌后迟到暂停忽略）、队列 7 项 WS 操作、`CHAT_SEND` 校验/限流/历史重连恢复、三开关权限拦截（含 `IMPORT_PLAYLIST` 无权拦截）。
- 未覆盖（留待 01d 与阶段 02+）：原 React 双浏览器实机联调、PostgreSQL 同数据集 20 房间性能对比（01d 收口）；外部歌单导入与第三方音源懒解析（阶段 02）；Redis 跨实例同步（阶段 03）。未部署。
