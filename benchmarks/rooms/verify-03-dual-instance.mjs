import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const PG_BIN = process.env.PG_BIN || 'D:\\Tools\\PostgreSQL\\bin'
const HOST = '127.0.0.1'
const JAR = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
await access(JAR)

async function freePort() {
  const srv = createServer().listen(0, HOST)
  await once(srv, 'listening')
  const { port } = srv.address()
  srv.close()
  await once(srv, 'close')
  return port
}

function pgTool(name) { return join(PG_BIN, name + '.exe') }

/**
 * Minimal RESP2 TCP broker supporting Lettuce Pub/Sub (SUBSCRIBE / UNSUBSCRIBE / PUBLISH / PING / CLIENT / HELLO)
 * with explicit stop()/start() on the same port for real Redis outage & recovery fault injection.
 */
function createResp2Broker(port) {
  let server = null
  const sockets = new Set()
  const channels = new Map() // channel -> Set<socket>
  let publishCount = 0

  function bulk(s) {
    const b = Buffer.from(s, 'utf8')
    return Buffer.concat([Buffer.from(`$${b.length}\r\n`), b, Buffer.from('\r\n')])
  }

  function handleCommand(sock, args) {
    if (!args.length) return
    const cmd = args[0].toUpperCase()
    if (cmd === 'HELLO') {
      sock.write('-ERR unknown command HELLO\r\n')
    } else if (cmd === 'PING') {
      sock.write(args[1] ? bulk(args[1]) : '+PONG\r\n')
    } else if (cmd === 'QUIT') {
      sock.end('+OK\r\n')
    } else if (cmd === 'SUBSCRIBE') {
      let count = 0
      for (const ch of args.slice(1)) {
        if (!channels.has(ch)) channels.set(ch, new Set())
        channels.get(ch).add(sock)
        for (const set of channels.values()) if (set.has(sock)) count++
        sock.write(Buffer.concat([Buffer.from('*3\r\n'), bulk('subscribe'), bulk(ch), Buffer.from(`:${count}\r\n`)]))
      }
    } else if (cmd === 'UNSUBSCRIBE') {
      for (const ch of args.slice(1)) {
        channels.get(ch)?.delete(sock)
        sock.write(Buffer.concat([Buffer.from('*3\r\n'), bulk('unsubscribe'), bulk(ch), Buffer.from(':0\r\n')]))
      }
    } else if (cmd === 'PUBLISH') {
      const ch = args[1] || ''
      const msg = args[2] || ''
      publishCount++
      const subs = channels.get(ch)
      let delivered = 0
      if (subs) {
        const frame = Buffer.concat([Buffer.from('*3\r\n'), bulk('message'), bulk(ch), bulk(msg)])
        for (const sub of subs) {
          if (!sub.destroyed) { sub.write(frame); delivered++ }
        }
      }
      sock.write(`:${delivered}\r\n`)
    } else {
      sock.write('+OK\r\n')
    }
  }

  function parseResp(sock, state) {
    while (state.buf.length > 0) {
      if (state.buf[0] !== 42) { // '*'
        const nl = state.buf.indexOf('\r\n')
        if (nl < 0) return
        const line = state.buf.subarray(0, nl).toString('utf8').trim()
        state.buf = state.buf.subarray(nl + 2)
        if (line) handleCommand(sock, line.split(/\s+/))
        continue
      }
      const nl = state.buf.indexOf('\r\n')
      if (nl < 0) return
      const argc = Number(state.buf.subarray(1, nl).toString('utf8'))
      let offset = nl + 2
      const args = []
      let complete = true
      for (let i = 0; i < argc; i++) {
        const lenNl = state.buf.indexOf('\r\n', offset)
        if (lenNl < 0) { complete = false; break }
        const len = Number(state.buf.subarray(offset + 1, lenNl).toString('utf8'))
        const dataStart = lenNl + 2
        if (state.buf.length < dataStart + len + 2) { complete = false; break }
        args.push(state.buf.subarray(dataStart, dataStart + len).toString('utf8'))
        offset = dataStart + len + 2
      }
      if (!complete) return
      state.buf = state.buf.subarray(offset)
      handleCommand(sock, args)
    }
  }

  return {
    port,
    get publishCount() { return publishCount },
    async start() {
      server = createServer(sock => {
        sockets.add(sock)
        const state = { buf: Buffer.alloc(0) }
        sock.on('data', chunk => {
          state.buf = Buffer.concat([state.buf, chunk])
          parseResp(sock, state)
        })
        const cleanup = () => {
          sockets.delete(sock)
          for (const subs of channels.values()) subs.delete(sock)
        }
        sock.on('close', cleanup)
        sock.on('error', cleanup)
      })
      server.listen(port, HOST)
      await once(server, 'listening')
    },
    async stop() {
      for (const s of sockets) s.destroy()
      sockets.clear()
      channels.clear()
      if (server) {
        const s = server
        server = null
        await new Promise(resolve => s.close(() => resolve()))
      }
    }
  }
}

async function startJavaInstance(label, pgPort, dbName, redisPort, workDir) {
  const child = spawn('java', [
    '-Djava.io.tmpdir=' + workDir, '-jar', JAR,
    '--server.port=0', '--server.address=' + HOST,
    '--spring.datasource.url=jdbc:postgresql://127.0.0.1:' + pgPort + '/' + dbName,
    '--spring.datasource.username=postgres', '--spring.datasource.password=',
    '--spring.datasource.hikari.maximum-pool-size=10',
    '--app.redis.enabled=true',
    '--spring.data.redis.host=' + HOST,
    '--spring.data.redis.port=' + redisPort,
    '--app.sync.reconcile-interval-ms=250',
    '--app.catalog.storage-dir=' + join(workDir, 'cat-' + label)
  ], {
    cwd: workDir, stdio: ['ignore', 'pipe', 'inherit'],
    env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: workDir, TEMP: workDir }
  })
  const exited = new Promise(resolve => child.once('close', resolve))
  const lines = createInterface({ input: child.stdout })
  const port = await new Promise((resolve, reject) => {
    child.once('error', reject)
    lines.on('close', () => reject(new Error(label + ' exited before startup')))
    const timer = setTimeout(() => reject(new Error(label + ' startup timeout')), 30000)
    timer.unref()
    lines.on('line', line => {
      const m = line.match(/Tomcat started on port (\d+) /)
      if (m) { clearTimeout(timer); resolve(Number(m[1])) }
    })
  })
  const health = await fetch(`http://${HOST}:${port}/health`, { signal: AbortSignal.timeout(3000) })
  assert.equal(health.status, 200)
  return { label, port, pid: child.pid, stop: async () => { child.kill(); await exited } }
}

async function postOp(port, body) {
  const res = await fetch(`http://${HOST}:${port}/api/room-operate`, {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify(body), signal: AbortSignal.timeout(5000)
  })
  assert.equal(res.status, 200)
  return res.json()
}

async function connectWs(port, roomId, clientId) {
  const ws = new WebSocket(`ws://${HOST}:${port}/ws`)
  const messages = []
  ws.onmessage = ({ data }) => messages.push({ at: performance.now(), msg: JSON.parse(data) })
  const send = (op, extra = {}) => ws.send(JSON.stringify({
    operateType: op, roomId, 'x-pt-local-id': clientId, 'x-pt-stamp': Date.now(), ...extra
  }))
  async function waitFor(type, match = () => true, start = 0, timeoutMs = 4000) {
    const end = performance.now() + timeoutMs
    while (performance.now() < end) {
      if (type === 'closed' && ws.readyState === WebSocket.CLOSED) return { at: performance.now() }
      const hit = messages.find((entry, idx) => idx >= start && entry.msg.responseType === type && match(entry.msg))
      if (hit) return hit
      await delay(5)
    }
    throw new Error('Timeout waiting for ' + type)
  }
  await waitFor('CONNECTED')
  send('FIRST_SEND')
  const initStatus = (await waitFor('NEW_STATUS')).msg.roomStatus
  await waitFor('ROOM_NOTICE_HISTORY')
  return { ws, messages, send, waitFor, initStatus }
}

function percentile(sorted, p) {
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}

const workDir = await mkdtemp(join(tmpdir(), 'listen-03-dual-'))
const pgData = join(workDir, 'pgdata')
const pgLog = join(workDir, 'pg.log')
const pgPort = await freePort()
const redisPort = await freePort()
const broker = createResp2Broker(redisPort)
let pgStarted = false
let instA = null
let instB = null

try {
  execFileSync(pgTool('initdb'), ['-D', pgData, '-U', 'postgres', '-A', 'trust', '--encoding=UTF8', '--locale=C'], { stdio: 'ignore' })
  execFileSync(pgTool('pg_ctl'), ['-D', pgData, '-l', pgLog, '-o', `-h ${HOST} -p ${pgPort}`, 'start'], { stdio: 'ignore' })
  pgStarted = true
  execFileSync(pgTool('psql'), ['-h', HOST, '-p', String(pgPort), '-U', 'postgres', '-d', 'postgres', '-v', 'ON_ERROR_STOP=1', '-c', 'CREATE DATABASE sync_03'], { stdio: 'pipe' })
  await broker.start()
  console.log(`INFRA_READY pg=${pgPort} redis=${redisPort}`)

  instA = await startJavaInstance('A', pgPort, 'sync_03', redisPort, workDir)
  instB = await startJavaInstance('B', pgPort, 'sync_03', redisPort, workDir)
  console.log(`INSTANCES_READY A=${instA.pid}:${instA.port} B=${instB.pid}:${instB.port}`)

  // === SUITE 1: Bidirectional rename (room-rename.md replay), playback/perms/queue/chat, cross-node stale close, spectator isolation ===
  const ownerId = randomUUID()
  const memberId = randomUUID()
  const specId = randomUUID()
  const mainRoom = (await postOp(instA.port, {
    operateType: 'CREATE', nickName: 'owner', roomName: 'before',
    roomData: {
      infoType: 'podcast', audioUrl: 'https://example.invalid/t1.mp3', title: 'T1',
      queue: {
        items: [
          { id: 't1', sourceType: 'audio', title: 'T1', audioUrl: 'https://example.invalid/t1.mp3' },
          { id: 't2', sourceType: 'audio', title: 'T2', audioUrl: 'https://example.invalid/t2.mp3' },
          { id: 't3', sourceType: 'audio', title: 'T3', audioUrl: 'https://example.invalid/t3.mp3' }
        ], currentIndex: 0, playMode: 'sequence'
      }
    },
    'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now()
  })).data.roomId
  await postOp(instA.port, { operateType: 'ENTER', roomId: mainRoom, nickName: 'owner', 'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now() })
  await postOp(instB.port, { operateType: 'ENTER', roomId: mainRoom, nickName: 'member', 'x-pt-local-id': memberId, 'x-pt-stamp': Date.now() })

  const specRoom = (await postOp(instB.port, {
    operateType: 'CREATE', nickName: 'spec', roomName: 'spectator',
    roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/spec.mp3' },
    'x-pt-local-id': specId, 'x-pt-stamp': Date.now()
  })).data.roomId
  await postOp(instB.port, { operateType: 'ENTER', roomId: specRoom, nickName: 'spec', 'x-pt-local-id': specId, 'x-pt-stamp': Date.now() })

  const wsA = await connectWs(instA.port, mainRoom, ownerId)
  const wsB = await connectWs(instB.port, mainRoom, memberId)
  const wsSpec = await connectWs(instB.port, specRoom, specId)
  const specInitLen = wsSpec.messages.length

  // A -> B rename & B -> A rename (exact room-rename.md replay)
  await postOp(instA.port, { operateType: 'SET_ROOM_NAME', roomId: mainRoom, nickName: 'owner', roomName: 'after', 'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now() })
  await wsA.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'after')
  await wsB.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'after')

  await postOp(instB.port, { operateType: 'SET_ROOM_NAME', roomId: mainRoom, nickName: 'owner', roomName: 'reverse', 'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now() })
  await wsA.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'reverse')
  await wsB.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'reverse')

  // Cross-instance playback, permissions, queue, chat
  wsA.send('SET_PLAYER', { playStatus: 'PLAYING', speedRate: '1.2', contentStamp: 4200 })
  await wsB.waitFor('NEW_STATUS', m => m.roomStatus.playStatus === 'PLAYING' && m.roomStatus.contentStamp === 4200)
  await postOp(instA.port, {
    operateType: 'SET_ROOM_PERMISSIONS', roomId: mainRoom, nickName: 'owner',
    permissions: { memberCanImportPlaylist: false }, 'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now()
  })
  await wsB.waitFor('ROOM_INFO', m => m.roomInfo.permissions?.memberCanImportPlaylist === false)
  wsB.send('CHAT_SEND', { content: 'cross-instance-hello' })
  await wsA.waitFor('CHAT_MESSAGE', m => m.chatMessage.content === 'cross-instance-hello')
  assert.equal(wsSpec.messages.length, specInitLen, 'Spectator room received leaked events!')
  console.log('SUITE1_PASS bidirectional_rename=OK media_chat_perms=OK spectator_leaks=0 redis_publishes=' + broker.publishCount)

  // Cross-instance stale WS close: temp member connects on B, calls LEAVE on A -> B's WS closes!
  const leaverId = randomUUID()
  await postOp(instB.port, { operateType: 'ENTER', roomId: mainRoom, nickName: 'leaver', 'x-pt-local-id': leaverId, 'x-pt-stamp': Date.now() })
  const wsLeaverB = await connectWs(instB.port, mainRoom, leaverId)
  await postOp(instA.port, { operateType: 'LEAVE', roomId: mainRoom, nickName: 'leaver', 'x-pt-local-id': leaverId, 'x-pt-stamp': Date.now() })
  await wsLeaverB.waitFor('closed')
  console.log('SUITE1_STALE_CLOSE cross_instance_leave_closed_B=true')

  // === SUITE 2: Cross-instance concurrency (capacity cap <= 15 & duplicate auto-advance == 1) ===
  const capOwner = randomUUID()
  const capRoom = (await postOp(instA.port, {
    operateType: 'CREATE', nickName: 'c0', roomName: 'cap-room',
    roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/c.mp3' },
    'x-pt-local-id': capOwner, 'x-pt-stamp': Date.now()
  })).data.roomId
  for (let i = 0; i < 14; i++) {
    const r = await postOp(i % 2 === 0 ? instA.port : instB.port, {
      operateType: 'ENTER', roomId: capRoom, nickName: 'u' + i, 'x-pt-local-id': 'cap-u-' + i, 'x-pt-stamp': Date.now()
    })
    assert.equal(r.code, '0000')
  }
  const raceEntries = await Promise.all(Array.from({ length: 8 }, (_, i) =>
    postOp(i % 2 === 0 ? instA.port : instB.port, {
      operateType: 'ENTER', roomId: capRoom, nickName: 'race-' + i, 'x-pt-local-id': 'race-' + i, 'x-pt-stamp': Date.now()
    }).then(r => r.code)
  ))
  assert.equal(raceEntries.filter(c => c === '0000').length, 1)
  assert.equal(raceEntries.filter(c => c === 'R0001').length, 7)

  // Duplicate auto-advance across A and B fromIndex=0 -> advances exactly once to t2
  const advStartA = wsA.messages.length
  const advStartB = wsB.messages.length
  wsA.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 0 })
  wsB.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 0 })
  await wsA.waitFor('NEW_STATUS', m => m.roomStatus.currentItemId === 't2', advStartA)
  await wsB.waitFor('NEW_STATUS', m => m.roomStatus.currentItemId === 't2', advStartB)
  await delay(250)
  const hbAfterAdv = await postOp(instA.port, { operateType: 'HEARTBEAT', roomId: mainRoom, nickName: 'owner', 'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now() })
  assert.equal(hbAfterAdv.data.currentIndex, 1)
  assert.equal(hbAfterAdv.data.currentItemId, 't2')
  console.log('SUITE2_PASS cap_race_winners=1 auto_advance_final=t2')

  // === SUITE 3: Redis outage -> PG reconciliation fallback -> Redis restart recovery ===
  await broker.stop()
  await delay(150)
  const tDown = performance.now()
  const downRes = await postOp(instA.port, {
    operateType: 'SET_ROOM_NAME', roomId: mainRoom, nickName: 'owner', roomName: 'during-redis-down',
    'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now()
  })
  assert.equal(downRes.code, '0000')
  const downRecv = await wsB.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'during-redis-down', 0, 5000)
  const fallbackMs = Number((downRecv.at - tDown).toFixed(1))

  await broker.start()
  // Allow Lettuce auto-reconnect to re-subscribe
  await delay(1200)
  const pubBefore = broker.publishCount
  const tUp = performance.now()
  await postOp(instA.port, {
    operateType: 'SET_ROOM_NAME', roomId: mainRoom, nickName: 'owner', roomName: 'after-redis-up',
    'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now()
  })
  const upRecv = await wsB.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'after-redis-up', 0, 5000)
  const recoveredMs = Number((upRecv.at - tUp).toFixed(1))
  assert.ok(broker.publishCount > pubBefore, 'Expected Redis publish to resume after recovery')
  console.log(`SUITE3_PASS redis_down_fallback_ms=${fallbackMs} redis_recovered_ms=${recoveredMs}`)

  // === SUITE 4: Instance B crash + restart -> reconnect aligns directly to latest snapshot without replaying intermediate switches ===
  wsB.ws.close()
  wsSpec.ws.close()
  await instB.stop()
  // Two switches while B is offline. Only the last state belongs in B's snapshot.
  const offlineStart = wsA.messages.length
  wsA.send('SET_QUEUE_INDEX', { index: 0 })
  await wsA.waitFor('NEW_STATUS', m => m.roomStatus.currentItemId === 't1', offlineStart)
  wsA.send('SET_QUEUE_INDEX', { index: 2 })
  const finalTrack = (await wsA.waitFor('NEW_STATUS', m => m.roomStatus.currentItemId === 't3', offlineStart)).msg.roomStatus
  await postOp(instA.port, {
    operateType: 'SET_ROOM_NAME', roomId: mainRoom, nickName: 'owner', roomName: 'after-b-restart',
    'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now()
  })
  const restartAt = performance.now()
  instB = await startJavaInstance('B2', pgPort, 'sync_03', redisPort, workDir)
  const readyAt = performance.now()
  const wsB2 = await connectWs(instB.port, mainRoom, memberId)
  const snapshotAt = performance.now()
  const restartMs = Math.round(snapshotAt - restartAt)
  console.log('RESTART_SNAPSHOT', JSON.stringify({ restartMs, afterHealthMs: Math.round(snapshotAt - readyAt) }))
  assert.equal(wsB2.initStatus.roomName, 'after-b-restart')
  assert.equal(wsB2.initStatus.currentItemId, 't3')
  assert.deepEqual(wsB2.initStatus.queue, finalTrack.queue)
  for (const field of ['playEpoch', 'playStatus', 'operateStamp', 'contentStamp', 'speedRate']) {
    assert.equal(wsB2.initStatus[field], finalTrack[field], field)
  }
  assert.equal(wsB2.initStatus.permissions.memberCanImportPlaylist, false)
  await delay(550)
  assert.equal(wsB2.messages.filter(e => e.msg.responseType === 'NEW_STATUS').length, 1, 'Must not replay intermediate track switches')
  assert.ok(restartMs <= 10000, 'B restart to complete snapshot exceeded 10 seconds')
  wsA.ws.close()
  wsB2.ws.close()
  console.log(`SUITE4_PASS restarted_B=${instB.pid}:${instB.port} snapshot_name=after-b-restart current=t3 replayed_switches=0`)

  // === SUITE 5: Performance Gate — 20 rooms x 50 renames (1,000 cross-instance commands), P99 <= 500ms ===
  const BENCH_ROOMS = 20
  const RENAMES_PER_ROOM = 50
  const benchRooms = []
  for (let i = 0; i < BENCH_ROOMS; i++) {
    const oId = randomUUID()
    const mId = randomUUID()
    const rId = (await postOp(instA.port, {
      operateType: 'CREATE', nickName: 'bo-' + i, roomName: 'b0-' + i,
      roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/b' + i + '.mp3' },
      'x-pt-local-id': oId, 'x-pt-stamp': Date.now()
    })).data.roomId
    await postOp(instA.port, { operateType: 'ENTER', roomId: rId, nickName: 'bo-' + i, 'x-pt-local-id': oId, 'x-pt-stamp': Date.now() })
    await postOp(instB.port, { operateType: 'ENTER', roomId: rId, nickName: 'bm-' + i, 'x-pt-local-id': mId, 'x-pt-stamp': Date.now() })
    const remoteWs = await connectWs(instB.port, rId, mId)
    benchRooms.push({ idx: i, rId, oId, mId, remoteWs })
  }

  // Verify unauthorized member rename attempts across instances are 100% rejected
  let unauthorizedAccepted = 0
  await Promise.all(benchRooms.slice(0, 5).map(async b => {
    const res = await postOp(instB.port, {
      operateType: 'SET_ROOM_NAME', roomId: b.rId, nickName: 'bm-' + b.idx, roomName: 'unauth',
      'x-pt-local-id': b.mId, 'x-pt-stamp': Date.now()
    })
    if (res.code !== 'E4003') unauthorizedAccepted++
  }))

  const latencies = []
  let lost = 0
  let duplicates = 0
  const startBench = performance.now()
  await Promise.all(benchRooms.map(async b => {
    const seen = new Set()
    for (let k = 1; k <= RENAMES_PER_ROOM; k++) {
      const targetName = `r${b.idx}-s${k}`
      const scanFrom = b.remoteWs.messages.length
      const tEmit = performance.now()
      const res = await postOp(instA.port, {
        operateType: 'SET_ROOM_NAME', roomId: b.rId, nickName: 'bo-' + b.idx, roomName: targetName,
        'x-pt-local-id': b.oId, 'x-pt-stamp': Date.now()
      })
      assert.equal(res.code, '0000')
      try {
        const hit = await b.remoteWs.waitFor('ROOM_INFO', m => m.roomInfo.roomName === targetName, scanFrom, 5000)
        latencies.push(hit.at - tEmit)
      } catch {
        lost++
      }
    }
    const allRenames = b.remoteWs.messages
      .filter(e => e.msg.responseType === 'ROOM_INFO' && e.msg.roomInfo.roomName != null)
      .map(e => e.msg.roomInfo.roomName)
    for (const name of allRenames) {
      if (seen.has(name)) duplicates++
      seen.add(name)
    }
    b.remoteWs.ws.close()
  }))
  const benchMs = Number((performance.now() - startBench).toFixed(1))
  latencies.sort((a, b) => a - b)
  const p50 = Number(percentile(latencies, 50).toFixed(2))
  const p95 = Number(percentile(latencies, 95).toFixed(2))
  const p99 = Number(percentile(latencies, 99).toFixed(2))
  const max = Number(latencies[latencies.length - 1].toFixed(2))

  console.log('SUITE5_PERF', JSON.stringify({
    rooms: BENCH_ROOMS, renamesPerRoom: RENAMES_PER_ROOM, total: BENCH_ROOMS * RENAMES_PER_ROOM,
    delivered: latencies.length, lost, duplicates, unauthorizedAccepted,
    p50, p95, p99, max, totalMs: benchMs, pass: lost === 0 && duplicates === 0 && unauthorizedAccepted === 0 && p99 <= 500
  }))
  assert.equal(lost, 0)
  assert.equal(duplicates, 0)
  assert.equal(unauthorizedAccepted, 0)
  assert.ok(p99 <= 500, `Cross-instance P99 ${p99}ms exceeded 500ms`)
} finally {
  if (instA) await instA.stop().catch(() => {})
  if (instB) await instB.stop().catch(() => {})
  await broker.stop().catch(() => {})
  if (pgStarted) {
    try { execFileSync(pgTool('pg_ctl'), ['-D', pgData, '-m', 'fast', 'stop'], { stdio: 'ignore' }) } catch {}
  }
  await rm(workDir, { recursive: true, force: true, maxRetries: 5 })
}
console.log('PASS 03 dual-instance sync, fault injection & P99 benchmark completed and cleaned up')
