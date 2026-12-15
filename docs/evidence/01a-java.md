# 01a Java 单实例验收

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。保留网易云后端、部署脚本、Vite 和原有文档改动。本次新增 [Java 工程](../../backend/pom.xml)、[Java 启动器](../../benchmarks/rooms/run-java.mjs)和交接资料。原 [Node 基线](01a-node.md)与[共享契约](../../benchmarks/rooms/contract.mjs)未改。契约文件开工、结束时的 SHA-256 均为 `D02107295799B193E977E208340795C3BE081F35572B4814BA88D80C53818993`。

## 复跑

在仓库根目录使用 PowerShell。PATH 中的 `java` 和 `javac` 都应来自 JDK 21。此机 JAVA_HOME 原指向 17，下列设置只影响当前终端。用 [Node 基线准备步骤](01a-node.md#复跑)取得 `$node22`，或将其设为本机 Node 22 可执行文件的完整路径。Node 后端需已安装兼容 Node 22 的依赖。

```powershell
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
Push-Location backend
try {
    .\mvnw.cmd -B -ntp clean verify
    if ($LASTEXITCODE -ne 0) { throw 'Java build failed' }
} finally {
    Pop-Location
}
$baseline = & $node22 benchmarks/rooms/run-node.mjs
if ($LASTEXITCODE -ne 0) { throw 'Node failed' }
$baseline
1..3 | ForEach-Object {
    $run = & $node22 benchmarks/rooms/run-java.mjs
    if ($LASTEXITCODE -ne 0) { throw 'Java failed' }
    $run
    $diff = Compare-Object $baseline[1..($baseline.Length-2)] $run[1..($run.Length-2)] -CaseSensitive -SyncWindow 0
    if ($diff) { throw 'Event sequence mismatch' }
}
```

Maven Wrapper 3.3.4 使用 Maven 3.9.12 构建 Spring Boot 4.0.3。Java 进程使用回环地址、系统分配端口和独立 H2 内存库，启动器核对 PID、端口、健康响应与数据库连接。首次拉取构建依赖需要本地缓存或访问 Maven 仓库。测试仅使用虚构音频地址。

## 失败与修复

| 步骤 | 实际结果 | 处理 |
|---|---|---|
| 启动器检查 | 退出 1，HTTP 服务已监听，连接池还未初始化 | 先请求执行 SQL 的健康接口，再确认 H2 连接 |
| 首次运行契约，PID 28168，端口 33260 | 健康通过，CREATE 预期 HTTP 200，实际 404，退出 1 | 增加房间接口、数据库事务和 WebSocket |
| 客户端省略 isPersistent | CREATE 实际 400，退出 1 | 改用可空 Boolean，只有显式 true 才是常驻房间 |
| 首次通过，PID 5712，端口 47517 | 六步通过，退出 0 | 继续补充并发测试并干净构建 |

## 最终结果

JDK 21.0.13.1 执行 `clean verify` 退出 0。[四项 Java 测试](../../backend/src/test/java/com/allcanlisten/room/RoomServiceTest.java)全部通过，无跳过。覆盖满员后重复入房保留身份、跨房未入房身份被拒且失败不写通知、8 个并发请求争最后一个席位仅 1 个成功，以及 20 轮订阅和改名竞态。竞态测试用模拟 WebSocket 会话，允许快照已包含新名字，或旧快照和历史之后收到一次新名字。最后席位测试直接调用事务服务，绕开进程内的广播锁。

Node 22.24.0 与 SQLite 复跑一次，PID/端口为 36108/14414。Java 与 H2 复跑三次，分别为 14188/14420、38396/14426、19588/14432。全部退出 0。去掉每轮启动和清理行后，三轮 HTTP 操作结果和脱敏 WebSocket 事件顺序均与 Node 一致。已核对无遗留测试进程和临时目录。

```text
owner CREATE 0000
owner ENTER 0000
member ENTER 0000
owner SET_ROOM_NAME 0000
member SET_ROOM_NAME E4003
member HEARTBEAT 0000
owner SET_ROOM_NAME 0000
owner CONNECTED → NEW_STATUS(before) → CHAT_HISTORY → ROOM_NOTICE_HISTORY → ROOM_INFO(after) → ROOM_NOTICE → HEARTBEAT → ROOM_INFO(final) → ROOM_NOTICE → HEARTBEAT notices=2
member CONNECTED → NEW_STATUS(before) → CHAT_HISTORY → ROOM_NOTICE_HISTORY → ROOM_INFO(after) → ROOM_NOTICE → HEARTBEAT → ROOM_INFO(final) → ROOM_NOTICE → HEARTBEAT notices=2
member CONNECTED → NEW_STATUS(final) → CHAT_HISTORY → ROOM_NOTICE_HISTORY notices=0
outsider CONNECTED notices=0
```

## 结论边界

[六步契约](../plans/01a-room-contract.md#契约与断言)通过。成员改名被拒后，HTTP 心跳仍读到 `after`。未入房连接收到握手后关闭。测试比较公开的关键字段与事件顺序，未逐字节比较所有响应。

[房间服务](../../backend/src/main/java/com/allcanlisten/room/RoomService.java)在同一事务里更新状态与写入通知，使用房间行锁保护席位。[连接处理](../../backend/src/main/java/com/allcanlisten/room/RoomChannel.java)用进程内分段锁协调快照注册和提交后的广播。同步发送时慢连接可能拖慢同一分段的请求。通知历史只读最近 50 条，尚无持久化清理策略。

当前 H2 数据随进程销毁，常驻标志仅用于协议兼容。旧本地标识仍可由客户端声明，不能当作可信会话。播放状态仅为初始暂停，聊天历史为空。房主转让与退出、超时清理、完整播放队列、浏览器联调、PostgreSQL、Redis、跨进程恢复和性能均未验收。未部署。
