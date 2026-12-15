# 01a 单实例房间改名与权限

本任务验证原 React 客户端所依赖的最小房间流程。依据是 [R1 房间与权限](../PRD.md#r1-房间与权限)、[D1 房间兼容与身份](../DESIGN.md#d1-房间兼容与身份)和[阶段 01](../EXECUTION.md#01-java-房间与播放协议)。复跑见 [Node 基线](../evidence/01a-node.md)，当前进度见[交接](../HANDOFF.md)。

## 范围与环境

- 先核对工作区。新增语言无关的客户端脚本到 `benchmarks/rooms/`，Java 实现放 `backend/`，证据放 `docs/evidence/`。不改播放器、原有网易云接入和线上配置。
- 依次测试单个 Node 进程和单个 Java 进程。各用独立临时数据库、独立端口和虚构音频地址。关闭外部平台调用。脚本只接受本地测试目标，启动后核对进程身份和健康状态。
- 先运行原后端记录通过的行为。新服务可启动后，先记下对应业务断言的失败，再实现到通过。编译、端口、数据库连接或环境失败单独记录。

## 契约与断言

以 [HTTP 房间服务](../../server/src/roomService.ts)、[WebSocket 入口](../../server/src/websocket.ts)和[前端消费逻辑](../../src/hooks/useRoomPage.ts)为依据。HTTP 使用 `POST /api/room-operate`。两个用户各用独立会话、昵称与 `x-pt-local-id`。每次运行新建房间。

| 顺序 | 输入 | 必须观察到 |
|---|---|---|
| 1 | 甲发 `CREATE`，房名 `before`，`roomData` 包含 `infoType=podcast` 和虚构的 `audioUrl` | `0000` 和非空 `roomId`。创建不代替入房 |
| 2 | 甲、乙各发 `ENTER`，带相同房号 | 两个不同的成员标识，甲为房主，乙为普通成员 |
| 3 | 分别连 `/ws`，收到 `CONNECTED` 后发 `FIRST_SEND`，带房号、本地 ID 和 `x-pt-stamp` | 各收到 `NEW_STATUS`，房名为 `before`。等待 `CHAT_HISTORY` 和 `ROOM_NOTICE_HISTORY` 完成初始化 |
| 4 | 甲发 `SET_ROOM_NAME` 改为 `after` | HTTP 为 `0000`，双方各收到一次匹配房号和名字的 `ROOM_INFO`。系统通知单独计数 |
| 5 | 乙尝试改成 `denied`。两端发 WebSocket 心跳，乙另发 HTTP 心跳 | 改名返回 `E4003`，HTTP 心跳读回 `after`。两端心跳均有响应，均无 `denied` 成功事件 |
| 6 | 甲改成 `final`，等双方收到通知。乙断开后重新连接，收到 `CONNECTED` 再发 `FIRST_SEND` | 双方各收到一次 `final`，乙重连后快照仍为 `final`。另用未入房身份尝试订阅，不得获取房间内容 |

## 交付判定

1. 同一套脚本跑两次，只切换服务端和隔离环境。按语义比较随机 ID、时间戳、身份和事件顺序。限制等待时间，报告超时、重复、断开和权限错误，保留脱敏的两端事件序列。
2. 记录 Git 基线、工作区差异范围、环境、命令、退出码、实际值和未覆盖项。确保测试进程退出。更新[交接](../HANDOFF.md)，只将证实的结论写进[面试速读](../INTERVIEW.md)。
3. 本任务只验单实例兼容。认证强化、更多业务、浏览器和性能仍按 01 验收。双实例缺陷保留为 [03 回归依据](../evidence/room-rename.md)，不能在这里把漏消息写成正确结果。
