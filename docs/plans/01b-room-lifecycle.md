# 01b 房主与成员生命周期

本任务在 [01a 单实例房间改名与权限](01a-room-contract.md) 基础上，验证房主转让、权限变更、临时/常驻房间离房、常驻房间删除及旧连接失效。依据是 [R1 房间与权限](../PRD.md#r1-房间与权限)、[D1 房间兼容与身份](../DESIGN.md#d1-房间兼容与身份)和[阶段 01](../EXECUTION.md#01-java-房间与播放协议)。

## 范围与边界

- 保持 [01a 共享契约](../../benchmarks/rooms/contract.mjs)及 01a 启动器不变，作为回归基线。
- 新增语言无关的 01b 契约脚本 [contract-01b.mjs](../../benchmarks/rooms/contract-01b.mjs) 及 Node / Java 独立启动器，使用隔离端口和临时数据库，不连外部音源与生产库。
- 依据 [HTTP 房间服务](../../server/src/roomService.ts)、[权限规则](../../server/src/permissionService.ts) 与 [WebSocket 入口](../../server/src/websocket.ts)，区分两类断言：
  1. **新旧通用兼容断言（`verifyLifecycleCompat`）**：旧 Node 与新 Java 必须产出一致的 HTTP 返回码、状态字段与脱敏 WebSocket 事件序列。
  2. **旧连接失效断言（`verifyStaleConnections`）**：旧 Node 在 `LEAVE` 与 `DELETE_ROOM` 后不会主动断开已建立的 WebSocket，且 `HEARTBEAT` 不回查数据库成员与房间状态（记为旧实现已知缺陷）。Java 必须按 R1/D1/R3 在离房与删房后立即失效并关闭旧连接，不沿袭该缺陷。

## 兼容契约与断言

### 场景 A：临时房转让、权限变更与离房顺延

| 顺序 | 输入 | 必须观察到 |
|---|---|---|
| A1 | `alice` 建临时房 `temp-init`；`alice`、`bob`、`carol` 依次 `ENTER` 并完成 WS `FIRST_SEND` | `alice` 为房主，`bob`/`carol` 为成员，三者 `guestId` 互异；快照默认三项权限均为 `true`，`everyoneCanOperatePlayer=Y` |
| A2 | `bob` 调 `SET_ROOM_PERMISSIONS`；随后 `alice` 仅传 `memberCanControlPlayback=false`、`memberCanImportPlaylist=false` | `bob` 返回 `E4003`；`alice` 返回 `0000`，`memberCanManageQueue` 保留 `true`，`everyoneCanOperatePlayer=N`，三端均收到 `ROOM_INFO` 与 `ROOM_NOTICE(permission)` |
| A3 | `bob` 调 `TRANSFER_OWNER`；`alice` 依次传空目标、自己 `guestId`、不存在 `guestId`；最后转给 `bob` | 分别返回 `E4003`、`E4000`、`E4000`、`E4004`、`0000`；转给 `bob` 后返回 `iamOwner=N`、`ownerGuestId=bob`，三端收到 `ROOM_INFO` 与 `ROOM_NOTICE(permission)` |
| A4 | 转让后 `alice` 尝试改名与改权限；`bob` 改名为 `by-bob` 并开启 `memberCanControlPlayback=true` | 原房主 `alice` 均被拒 `E4003`；新房主 `bob` 成功 `0000`，三端收到改名与权限更新，无失败通知 |
| A5 | 普通成员 `alice` 发 `LEAVE`；随后 `alice` 调 HTTP `HEARTBEAT`/`LEAVE`/`SET_ROOM_NAME`，并建新 WS 发 `FIRST_SEND` | `LEAVE` 返回 `0000`，`bob`/`carol` 仅收到 `ROOM_NOTICE(member)`（无房主变更）；`alice` 离房后 HTTP 均 `E4003`，新 WS 在 `CONNECTED` 后被关闭 |
| A6 | `bob` 对临时房调 `DELETE_ROOM`；随后 `bob`（当前房主）发 `LEAVE` | `DELETE_ROOM` 返回 `E4000`；`bob` 离房后临时房自动顺延给 `carol`，`carol` 收到 `ROOM_INFO(ownerGuestId=carol)`、`ROOM_NOTICE(member)` 与 `ROOM_NOTICE(permission)` |
| A7 | `bob` 尝试改名与心跳；`carol` 改名为 `by-carol` 后发 `LEAVE`（最后一人离房）；`alice` 重新 `ENTER` 并连 WS | `bob` 均 `E4003`；`carol` 改名与离房均 `0000`，离房后 `carol` HTTP 心跳 `E4003`、新 WS 关闭；`alice` 重入后成为新房主，仍读到 `by-carol` 与已保存的权限配置 |

### 场景 B：常驻房房主离房保留归属与删除房间

| 顺序 | 输入 | 必须观察到 |
|---|---|---|
| B1 | `owner` 建常驻房 `perm-init`（`isPersistent=true`）；`owner`、`member` 入房并订阅 WS | `isPersistent=true`，双方完成初始化 |
| B2 | `owner` 发 `LEAVE`；`member` 发 HTTP `HEARTBEAT`、尝试 `SET_ROOM_NAME` 与 `DELETE_ROOM` | `member` 仅收到 `ROOM_NOTICE(member)`，不发生房主顺延；`HEARTBEAT` 中 `iamOwner=N`，改名与删房均 `E4003` |
| B3 | `owner` 重新 `ENTER` 并订阅 WS，改名为 `perm-back` | `owner` 恢复 `iamOwner=Y`、`roomRole=owner`，改名 `0000`，双方收到 `ROOM_INFO(perm-back)` |
| B4 | `member` 调 `DELETE_ROOM`；`owner` 调 `DELETE_ROOM`；再由 `owner` 重复调 `DELETE_ROOM` | `member` 返回 `E4003`；`owner` 首次返回 `0000`，双端收到 `ROOM_INFO(deleted=true)`；重复删房返回 `0000` |
| B5 | 删房后 `owner` 与 `member` 调 `ENTER`/`HEARTBEAT`/`SET_ROOM_NAME`/`SET_ROOM_PERMISSIONS`/`TRANSFER_OWNER`/`LEAVE`，并建新 WS 发 `FIRST_SEND` | HTTP 全部返回 `E4004`；新 WS 收到 `CONNECTED` 后被关闭 |

### 场景 C：旧连接失效（新旧分离核对）

| 场景 | 旧 Node 实际表现（已知缺陷） | Java 必须满足（D1/R1/R3） |
|---|---|---|
| 成员 `LEAVE` 后保持旧 WS 不关 | 旧 WS 仍能收后续广播和 WS `HEARTBEAT`（仅新 `FIRST_SEND` / 写操作被关） | 旧 WS 立即被服务端关闭，不得收到后续 `ROOM_INFO`/`ROOM_NOTICE`，旧 WS 发 `HEARTBEAT` 失败或被关 |
| 常驻房 `DELETE_ROOM` 后保持旧 WS 不关 | 收到 `ROOM_INFO(deleted=true)` 后旧 WS 仍保持打开并响应 WS `HEARTBEAT` | 发出 `ROOM_INFO(deleted=true)` 后服务端关闭房内全部旧 WS，后续不再接受心跳或订阅 |

## 交付判定

1. 01a 与 01b 契约脚本均在 Node 22.24.0 下运行并记录基线证据；Java 工程 `clean verify` 通过，01a 回归与 01b 连续三轮结果一致，且场景 C 在 Java 严格断言通过。
2. 保留工作区已有无关改动，清理所有测试进程与临时库，更新 [当前交接](../HANDOFF.md)。
