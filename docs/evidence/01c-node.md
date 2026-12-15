# 01c 单实例 Node 基线

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。保留 01a/01b 契约及工作区已有改动。新增 [01c 实施说明](../plans/01c-playback-queue-chat.md)、[01c 契约脚本](../../benchmarks/rooms/contract-01c.mjs) 与 [Node 启动器](../../benchmarks/rooms/run-node-01c.mjs)。测试使用虚构直链音频，不连外部音源与生产库。

## 复跑

```powershell
& $node22 benchmarks/rooms/run-node-01c.mjs
```

## 结果

- Node v22.24.0（PID `6436`，端口 `60734`，隔离 SQLite）退出码 `0`，测试进程与临时库均已清理。
- C1~C7 全部通过：初始队列、双端播控同步、队列增/挪/切/自动切歌防重/单曲循环/删歌/跳过、聊天 5 条成功 + 第 6 条限流 + 重连 `CHAT_HISTORY` 与状态恢复、以及关闭三开关后普通成员 9 项操作全部被 `OPERATION_ERROR` 拦截而房主不受限。
