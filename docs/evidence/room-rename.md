# 双进程改名复现记录

2026-12-14，Windows，Node 22.24.0。以 `7ed9ba3` 加现有未提交改动运行 `server/src/index.ts`。关闭网易云 OpenAPI，使用仅供本次试验的 SQLite 库和虚构音频地址。未请求外部音源。

## 通过条件和观测

两条连接都应按顺序收到两次房名变更，各一次。实际未通过。第一次单向试验只收到本地通知。第二次增加了反向操作和进程核对。

1. 分别启动 A 和 B，进程号为 33952、34580，回环端口为 63844、63851。两进程使用相同的 `SQLITE_DB_PATH`。
2. 使用 `POST /api/room-operate` 创建 `before`。房主在 A 入房，成员在 B 入房，各连对应的 `/ws` 并发送 `FIRST_SEND`。两边均收到初始状态和通知历史。
3. 房主经 A 发送 `SET_ROOM_NAME`，目标为 `after`。等待 1.5 秒，两端各发一次 WebSocket 心跳，再等 0.3 秒。两边均收到心跳回包。B 的 HTTP 心跳读到 `after`。
4. 同一房主经 B 改为 `reverse`。等待 3 秒，A 的 HTTP 心跳读到 `reverse`。两条连接仍处于打开状态。
5. 收集从入房到试验结束的所有带房名的 `ROOM_INFO`。下方为第二次试验的观测输出，等待窗口不代表延迟基准。

```text
{"localRenameMessages":1,"remoteRenameMessages":0,"remoteHttpRoomName":"after","bothSocketsAlive":true}
reverseHttpRoomName reverse seen [{"open":true,"names":["after"]},{"open":true,"names":["reverse"]}]
B must see both changes
```

[房间服务](../../server/src/roomService.ts)写入后调用广播器。[广播器](../../server/src/websocket/broadcaster.ts)遍历本进程的连接集合。单独验证时，TypeScript 类型检查和 28 项网易云离线测试通过。它们不覆盖房间通知。
