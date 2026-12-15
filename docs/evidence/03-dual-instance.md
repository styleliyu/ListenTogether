# 03 双实例同步验收（PostgreSQL 16 + Spring Data Redis + 故障注入）

2026-12-14，Windows x64，`main` 的 `7ed9ba3` 加未提交工作区。本记录对应 [03 双实例同步计划](../plans/03-multi-instance-sync.md) 与 [阶段 03 验收项](../EXECUTION.md#03-双实例同步)，解决原 Node [双进程改名漏通知缺陷](room-rename.md)。全程在本地隔离环境完成，未提交、推送或部署。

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
& $node22 benchmarks/rooms/verify-03-dual-instance.mjs
```

## 真实故障发现与修复

| 阶段 | 观察到的真实故障 | 根因与修复 |
|---|---|---|
| 首跑 Suite 3（中断 Redis 后由 A 发改名） | `POST /api/room-operate` 触发 5 秒超时（`TimeoutError`），退出 1 | `RoomEventPublisher` 在 HTTP 请求线程上同步调用 `StringRedisTemplate.convertAndSend`，Redis 断连时被 Lettuce 默认 60s 超时阻塞，将已提交的 PostgreSQL 写操作拖死。修复：改为有界非阻塞异步派发（`DiscardOldestPolicy`）+ `spring.data.redis.timeout=300ms`，彻底解耦 HTTP 可用性与 Redis 状态 |
| 修复后复跑 | Suite 1~5 全部一次通过，退出 0 | 见下文完整实测数据 |

## 验收结果

- **Java 单元测试**：`clean verify`（PID `18272`）**20/20 通过**（新增 [RoomEventSyncTest.java](../../backend/src/test/java/com/allcanlisten/room/RoomEventSyncTest.java) 覆盖同 `requestId` 幂等回执复用、冲突参数 `E4009` 拒绝、重复/乱序远端提示仅按序投递一次、以及远端 `LEAVE` 触发本地旧连接关闭）。
- **双实例全链路 + 故障注入 + 基准**（[verify-03-dual-instance.mjs](../../benchmarks/rooms/verify-03-dual-instance.mjs)，隔离 PostgreSQL 16.14 端口 `17386` + 本地 RESP2 Pub/Sub Broker 端口 `17387` + 双 Java 实例 `A=26388:17413` / `B=15728:17427`）：
  - **Suite 1（双向同步与隔离）**：重放 [room-rename.md](room-rename.md)（A→B `after` 与 B→A `reverse` 双向均到达）；跨实例播控、权限、队列、聊天同步通过；在 A 触发 `LEAVE` 立即关闭连接在 B 的旧 WS；第三旁观房接收泄漏事件数为 **`0`**。
  - **Suite 2（跨实例并发不变量）**：14 人房跨 A/B 并发 8 个入房请求，仅 **1** 个 `0000`、**7** 个 `R0001`（绝不超员）；跨 A/B 同时上报 `ADVANCE_QUEUE(auto, fromIndex=0)` 仅推进一次至 `t2`。
  - **Suite 3（Redis 中断与恢复）**：关闭 Redis Broker 后 A 写改名成功，B 通过 PostgreSQL 对账在 **`218.2 ms`** 内追平（远快于 10 秒要求）；重启 Redis Broker 后 Lettuce 自动重连，推送延迟回落至 **`8.3 ms`**。
  - **Suite 4（节点 B 崩溃重启）**：杀掉实例 B、在 A 连续切歌至 `t3` 并改名 `after-b-restart`、重启实例 B（PID `20084` / 端口 `17474`），成员重连直接拿到最新快照（`after-b-restart`、`t3`），历史中间切歌重放次数为 **`0`**。
  - **Suite 5（20 房 × 50 改名性能门槛）**：

```json
{"rooms":20,"renamesPerRoom":50,"total":1000,"delivered":1000,"lost":0,"duplicates":0,"unauthorizedAccepted":0,"p50":15.77,"p95":24.11,"p99":37.9,"max":48.23,"totalMs":1001.1,"pass":true}
```

  - 1,000 次跨实例改名发出至远端 WS 实际收到：**`P50 = 15.77 ms`、`P95 = 24.11 ms`、`P99 = 37.90 ms`、`Max = 48.23 ms`**，0 丢失、0 重复、0 越权（门槛 `P99 ≤ 500 ms`）。

## 结论边界

- 本机 Windows 无独立 `redis-server` / Docker / WSL，本次双实例实验使用真实 **Spring Data Redis (Lettuce)** 经 TCP 连接本地标准 RESP2 Pub/Sub Broker + 真实 **PostgreSQL 16.14**；真实 Linux Redis 7 容器部署留待阶段 07 演练核对。
- 阶段 01（01a/01b/01c）与阶段 02（02a/02b）全量回归均已通过，无遗留进程与临时目录。
