# 01b 单实例 Node 基线

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。保留 [01a 契约](../../benchmarks/rooms/contract.mjs) 及工作区已有改动。新增 [01b 实施说明](../plans/01b-room-lifecycle.md)、[01b 契约脚本](../../benchmarks/rooms/contract-01b.mjs) 及 [Node 启动器](../../benchmarks/rooms/run-node-01b.mjs)。未连接生产库与外部音源。

## 复跑

使用与 [01a Node 基线](01a-node.md#复跑) 相同的 Node 22.24.0 运行时：

```powershell
& $node22 benchmarks/rooms/run-node-01b.mjs
```

## 结果

- Node v22.24.0（PID `14628`，端口 `60733`，隔离 SQLite）退出码 `0`，测试进程与临时目录均已清理。
- 场景 A（临时房权限三开关部分更新、房主转让与新旧房主改名权切换、普通成员离房、临时房禁止删房、房主离房自动顺延给下一位、最后一人离房后重入继承状态）与场景 B（常驻房房主离房不顺延、重入恢复房主、删除常驻房广播 `deleted=true`、删房后所有操作返回 `E4004` 且新 WS 关闭）全部通过。

## 旧实现已知缺陷（场景 C 观察）

以下行为为旧 Node 实现缺陷，已在 `verifyStaleConnections` 中实测复现，**Java 01b 不得沿袭**：

```text
STALE_LEAVE legacy_open=true legacy_hb=true legacy_leaked=true
STALE_DELETE legacy_open=true legacy_hb=true
```

- `LEAVE` 后旧 Node 不断开离房者的旧 WS，旧连接仍能收到后续 `ROOM_INFO` 广播并响应 WS `HEARTBEAT`。
- `DELETE_ROOM` 广播 `ROOM_INFO(deleted=true)` 后旧 Node 不关闭旧 WS，仍继续响应 WS `HEARTBEAT`。
