# 01a 单实例 Node 基线

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加当前工作区。保留已有网易云接入、服务端配置、Vite、部署和文档改动。本次仅新增房间测试和更新文档。未连接生产服务。

## 复跑

从仓库根目录运行，要求 Node 22.24.0 和与其兼容的 `server/node_modules`。本机默认 Node 26，以下 PowerShell 命令从本机 npm 缓存安装独立运行时，不改变项目依赖。已使用 Node 22 的环境直接运行最后一行中的脚本即可。

```powershell
$runtime = Join-Path $env:TEMP ("listen-runtime-" + [guid]::NewGuid().ToString("N"))
npm install --prefix $runtime --offline --ignore-scripts --no-audit --no-fund node-win-x64@22.24.0
$node22 = Join-Path $runtime "node_modules/node-win-x64/bin/node.exe"
& $node22 benchmarks/rooms/run-node.mjs
```

[启动脚本](../../benchmarks/rooms/run-node.mjs)启动一个 Node 子进程，核对其监听地址、临时 SQLite 路径、网易云关闭状态和健康响应。每轮使用新端口、新数据库和虚构录音地址。服务启动上限 15 秒，单次请求或等待事件上限 3 秒。结束时关闭服务并删除临时库。

## 结果

最终脚本连续三轮退出码均为 0。进程号与端口分别为 35624/23663、22152/23669、16232/23675。已复核进程退出，测试目录无残留。此前尝试通过 `npm exec --offline` 选择运行时出现 `ENOTCACHED`，退出码 1，未启动服务。上方独立安装方式可以复跑。

[六步断言](../plans/01a-room-contract.md#契约与断言)均通过。建房返回空成员列表，房主和成员分别入房，身份和角色可区分。成员改名收到 `E4003`，HTTP 心跳仍读到 `after`。两端每次改名都只收到一条房名更新，另各有两条系统通知。未入房连接在首次订阅后被关闭。

三轮的脱敏事件顺序相同。每次改名后的心跳均等待新的回包，以便观察同一连接上的延迟消息。

```text
owner  CONNECTED → NEW_STATUS(before) → CHAT_HISTORY → ROOM_NOTICE_HISTORY → ROOM_INFO(after) → ROOM_NOTICE → HEARTBEAT → ROOM_INFO(final) → ROOM_NOTICE → HEARTBEAT
member CONNECTED → NEW_STATUS(before) → CHAT_HISTORY → ROOM_NOTICE_HISTORY → ROOM_INFO(after) → ROOM_NOTICE → HEARTBEAT → ROOM_INFO(final) → ROOM_NOTICE → HEARTBEAT
member reconnect  CONNECTED → NEW_STATUS(final) → CHAT_HISTORY → ROOM_NOTICE_HISTORY
outsider CONNECTED → close
```

Java 端使用独立启动器，健康检查后调用[同一个客户端](../../benchmarks/rooms/contract.mjs)的 `await verifyRoom(port)`。本次仅验证旧后端在观察窗口内的行为。Java、浏览器、真实音频、PostgreSQL、并发性能和[双实例广播](room-rename.md)均不在本次验收范围。
