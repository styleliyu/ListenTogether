# 01c 播放控制、队列与聊天协议

本任务在 [01a 改名与权限](01a-room-contract.md) 和 [01b 房主与成员生命周期](01b-room-lifecycle.md) 基础上，迁移并验证单实例下的 WebSocket 播放同步、队列管理、聊天与限流以及三开关权限拦截。依据是 [R1 房间与权限](../PRD.md#r1-房间与权限)、[D1 房间兼容与身份](../DESIGN.md#d1-房间兼容与身份)、[websocket.ts](../../server/src/websocket.ts)、[playbackService.ts](../../server/src/playbackService.ts)、[queueService.ts](../../server/src/queueService.ts) 与 [chatService.ts](../../server/src/chatService.ts)。

## 范围与边界

- 保持 [01a 契约](../../benchmarks/rooms/contract.mjs) 与 [01b 契约](../../benchmarks/rooms/contract-01b.mjs) 不变，作为回归基线。
- 新增 [01c 契约脚本](../../benchmarks/rooms/contract-01c.mjs) 及 Node / Java 独立启动器，使用隔离端口、临时数据库与虚构直链音频，不发起外部音源请求。
- `IMPORT_PLAYLIST` 的外部歌单解析与缺直链曲目的第三方懒解析留待阶段 02；01c 覆盖直链队列条目以及无权限调用 `IMPORT_PLAYLIST` 时的 `OPERATION_ERROR` 拦截。
- Java 采用独立表 `room_queue_items` 与 `room_chat_messages` 存储队列与聊天历史（心跳不重写队列），在房间行锁事务内提交状态变更并同步写入通知，所有 WS 写操作先验活跃成员再验权限三开关。

## 契约与断言

| 顺序 | 输入 | 必须观察到 |
|---|---|---|
| C1 | `owner` 建房带初始 2 首直链队列（`t1`, `t2`），`owner`、`member` 入房并订阅 WS | 建房与 `NEW_STATUS` 均返回规范化 `queue`、`currentIndex=0`、`currentItemId=t1`、`playMode=sequence` |
| C2 | `owner` 发 `SET_PLAYER(PLAYING, 1.2x, 12345)`；`member` 发 `SET_PLAYER(PAUSED, 1x, 15000)` | 双方按序收到 `NEW_STATUS`，`operator` 为对应 `guestId`，倍速与进度一致 |
| C3 | `member` 发 `APPEND_QUEUE([t3, t4])` 与 `QUEUE_PLAY_NEXT(t4)` | 队列变为 `[t1, t4, t2, t3]`，`currentItemId` 保持 `t1`，双端收到 `NEW_STATUS` 与 `ROOM_NOTICE(queue)` |
| C4 | `owner` 发 `SET_QUEUE_INDEX(1)` 切到 `t4`；发 `ADVANCE_QUEUE(auto, fromIndex=1)` 推进到 `t2`；`member` 重复发 `ADVANCE_QUEUE(auto, fromIndex=1)` | 切到 `t4` 时 `content.audioUrl` 更新且 `contentStamp=0`；自动切歌推进到 `t2` 一次；迟到的重复 `fromIndex=1` 被忽略 |
| C5 | 切 `SET_PLAY_MODE(single)` 后 `ADVANCE_QUEUE(auto, fromIndex=2)`；切回 `sequence`，删 `t3`，队尾 `QUEUE_SKIP_CURRENT`，再删当前曲 `t2` | 单曲循环留在 `t2`；删非当前曲不改变 `currentItemId`；队尾跳过置 `PAUSED`；删当前曲后切到 `t4` |
| C6 | `member` 发空白聊天、连续发 5 条有效消息、再发第 6 条；重连 WS | 空白与第 6 条限流均单播 `OPERATION_ERROR` 不广播；5 条正常广播且重连 `CHAT_HISTORY` 与 `NEW_STATUS` 完整保留 |
| C7 | `owner` 关闭三项权限开关；`member` 依次尝试 9 种播控/队列/导入操作；随后 `owner` 发 `SET_PLAYER` 与 `APPEND_QUEUE` | `member` 全部收到对应 `OPERATION_ERROR` 且 `owner` 侧无任何状态污染；`owner` 操作正常广播 |

## 交付判定

1. 01c 契约脚本在 Node 22.24.0 基线与 Java 连续三轮退出码均为 0 且脱敏输出一致。
2. `backend` 内 `clean verify` 通过，01a 与 01b 回归全部通过；无遗留进程与临时库，更新 [当前交接](../HANDOFF.md)。
