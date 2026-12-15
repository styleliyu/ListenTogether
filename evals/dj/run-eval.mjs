import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { performance } from 'node:perf_hooks'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const PG_BIN = process.env.PG_BIN || 'D:\\Tools\\PostgreSQL\\bin'
const HOST = '127.0.0.1'
const JAR = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
const MODEL_PATH = fileURLToPath(new URL('../../recommendation/artifacts/model-v1.json', import.meta.url))
await access(JAR)
await access(MODEL_PATH)

function pgTool(name) { return join(PG_BIN, name + '.exe') }

async function freePort() {
  const srv = createServer().listen(0, HOST)
  await once(srv, 'listening')
  const { port } = srv.address()
  srv.close()
  await once(srv, 'close')
  return port
}

function pct(sorted, p) {
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}

function median(values) {
  const s = [...values].sort((a, b) => a - b)
  const mid = Math.floor(s.length / 2)
  return s.length % 2 ? s[mid] : (s[mid - 1] + s[mid]) / 2
}

async function req(port, path, { method = 'POST', token, body } = {}) {
  const headers = {}
  if (token) headers.authorization = 'Bearer ' + token
  if (body !== undefined) headers['content-type'] = 'application/json'
  const res = await fetch(`http://${HOST}:${port}${path}`, {
    method, headers, body: body !== undefined ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(10000)
  })
  return { status: res.status, json: await res.json() }
}

async function startJavaInstance({ label, pgPort, workDir, storageDir, schedulerEnabled, pollMs = 300 }) {
  const child = spawn('java', [
    '-Djava.io.tmpdir=' + workDir, '-jar', JAR,
    '--server.port=0', '--server.address=' + HOST,
    `--spring.datasource.url=jdbc:postgresql://${HOST}:${pgPort}/postgres`,
    '--spring.datasource.username=postgres', '--spring.datasource.password=',
    '--spring.datasource.hikari.maximum-pool-size=6',
    '--app.catalog.storage-dir=' + storageDir,
    '--app.recommend.model-path=' + MODEL_PATH,
    '--app.dj.instance-id=' + label,
    '--app.dj.scheduler-enabled=' + String(schedulerEnabled),
    '--app.dj.poll-interval-ms=' + String(pollMs),
    '--app.sync.reconcile-interval-ms=150',
    '--app.testing.fault-injection-enabled=true'
  ], {
    cwd: workDir, stdio: ['ignore', 'pipe', 'inherit'],
    env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: workDir, TEMP: workDir }
  })
  const exited = new Promise(resolve => child.once('close', resolve))
  const lines = createInterface({ input: child.stdout })
  const port = await new Promise((resolve, reject) => {
    child.once('error', reject)
    lines.on('close', () => reject(new Error(`${label} exited early`)))
    const timer = setTimeout(() => reject(new Error(`${label} startup timeout`)), 30000)
    timer.unref()
    lines.on('line', line => {
      const m = line.match(/Tomcat started on port (\d+) /)
      if (m) { clearTimeout(timer); resolve(Number(m[1])) }
    })
  })
  return {
    label, pid: child.pid, port,
    async stop() {
      lines.close()
      child.kill('SIGTERM')
      await Promise.race([exited, delay(5000)])
      if (child.exitCode === null) { child.kill('SIGKILL'); await exited }
    }
  }
}

async function connectWs(port, roomId, nickName, legacyId) {
  const ws = new WebSocket(`ws://${HOST}:${port}/ws`)
  const messages = []
  let err = null
  ws.onmessage = ({ data }) => {
    try { messages.push(JSON.parse(data)) } catch { err = new Error('bad ws json') }
  }
  ws.onerror = () => { err = new Error('ws error') }
  const send = (operateType, extra = {}) => ws.send(JSON.stringify({
    operateType, roomId, nickName, 'x-pt-local-id': legacyId, 'x-pt-stamp': Date.now(), ...extra
  }))
  async function waitFor(type, match = () => true, start = 0, timeoutMs = 5000) {
    const end = performance.now() + timeoutMs
    while (performance.now() < end) {
      if (err) throw err
      const hit = messages.find((m, idx) => idx >= start && m.responseType === type && match(m))
      if (hit) return hit
      await delay(5)
    }
    throw new Error(`WS timeout waiting for ${type}`)
  }
  await waitFor('CONNECTED')
  send('FIRST_SEND')
  await waitFor('NEW_STATUS')
  await waitFor('CHAT_HISTORY')
  await waitFor('ROOM_NOTICE_HISTORY')
  return { ws, messages, send, waitFor, close: () => { try { ws.close() } catch {} } }
}

const workDir = await mkdtemp(join(tmpdir(), 'listen-06-dj-'))
const pgData = join(workDir, 'pgdata')
const pgLog = join(workDir, 'pg.log')
const storageDir = join(workDir, 'catalog')
const pgPort = await freePort()
let pgStarted = false
const instances = []

try {
  execFileSync(pgTool('initdb'), ['-D', pgData, '-U', 'postgres', '-A', 'trust', '--encoding=UTF8', '--no-locale'], { stdio: 'ignore' })
  execFileSync(pgTool('pg_ctl'), ['-D', pgData, '-l', pgLog, '-o', `-p ${pgPort} -h ${HOST}`, 'start'], { stdio: 'ignore' })
  pgStarted = true
  console.log(`Isolated PostgreSQL 16 started on ${HOST}:${pgPort}`)

  // Start TWO Java instances sharing the SAME PostgreSQL 16 database
  const nodeA = await startJavaInstance({ label: 'dj-node-A', pgPort, workDir, storageDir, schedulerEnabled: false })
  instances.push(nodeA)
  const nodeB = await startJavaInstance({ label: 'dj-node-B', pgPort, workDir, storageDir, schedulerEnabled: false })
  instances.push(nodeB)
  console.log(`Dual Java instances ready: A(pid=${nodeA.pid},port=${nodeA.port}) B(pid=${nodeB.pid},port=${nodeB.port})`)

  async function makeUsers(tag) {
    const aL = `${tag}-owner-${randomUUID().slice(0, 6)}`
    const bL = `${tag}-bob-${randomUUID().slice(0, 6)}`
    const cL = `${tag}-carol-${randomUUID().slice(0, 6)}`
    const owner = (await req(nodeA.port, '/api/auth/session', { body: { nickName: 'Owner', legacyLocalId: aL } })).json.data
    const bob = (await req(nodeA.port, '/api/auth/session', { body: { nickName: 'Bob', legacyLocalId: bL } })).json.data
    const carol = (await req(nodeA.port, '/api/auth/session', { body: { nickName: 'Carol', legacyLocalId: cL } })).json.data
    return {
      owner: { ...owner, legacyId: aL },
      bob: { ...bob, legacyId: bL },
      carol: { ...carol, legacyId: cL }
    }
  }

  async function makeRoom(port, users, initialItems) {
    const items = initialItems || [{
      id: 'manual-0', recordingId: 'rec-midnight-rain-studio', sourceType: 'self_hosted',
      title: 'Midnight Rain', artist: 'Quiet Studio Ensemble', audioUrl: 'https://example.invalid/base.mp3'
    }]
    const created = (await req(port, '/api/room-operate', {
      body: {
        operateType: 'CREATE', nickName: 'Owner', roomName: 'dj-eval',
        roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/base.mp3', title: items[0].title, queue: { items, currentIndex: 0, playMode: 'sequence' } },
        'x-pt-local-id': users.owner.legacyId, 'x-pt-stamp': Date.now()
      }
    })).json.data
    const roomId = created.roomId
    await req(port, '/api/room-operate', { body: { operateType: 'ENTER', roomId, nickName: 'Owner', 'x-pt-local-id': users.owner.legacyId, 'x-pt-stamp': Date.now() } })
    const bobEnter = (await req(port, '/api/room-operate', { body: { operateType: 'ENTER', roomId, nickName: 'Bob', 'x-pt-local-id': users.bob.legacyId, 'x-pt-stamp': Date.now() } })).json.data
    await req(port, '/api/room-operate', { body: { operateType: 'ENTER', roomId, nickName: 'Carol', 'x-pt-local-id': users.carol.legacyId, 'x-pt-stamp': Date.now() } })
    return { roomId, bobGuestId: bobEnter.guestId }
  }

  // ==================== 1. Dual-Instance Lease Contention (Only 1 Append!) ====================
  const u1 = await makeUsers('dual')
  const { roomId: r1 } = await makeRoom(nodeA.port, u1)
  const wsA1 = await connectWs(nodeA.port, r1, 'Owner', u1.owner.legacyId)
  const wsB1 = await connectWs(nodeB.port, r1, 'Bob', u1.bob.legacyId)

  const toggleOn = await req(nodeA.port, `/api/dj/rooms/${r1}/toggle`, { token: u1.owner.token, body: { enabled: true, targetBuffer: 2 } })
  assert.equal(toggleOn.status, 200)
  assert.equal(toggleOn.json.data.enabled, true)

  const startB = wsB1.messages.length
  const [tickA, tickB] = await Promise.all([
    req(nodeA.port, `/api/dj/rooms/${r1}/tick`, { token: u1.owner.token, body: { simulateDelayMs: 220, autoRetryOnContextShift: false } }),
    req(nodeB.port, `/api/dj/rooms/${r1}/tick`, { token: u1.bob.token, body: { simulateDelayMs: 220, autoRetryOnContextShift: false } })
  ])
  const wins = (tickA.json.data.appended ? 1 : 0) + (tickB.json.data.appended ? 1 : 0)
  assert.equal(wins, 1, `Expected exactly 1 cross-instance append, got ${wins}`)
  // Instance B WS client must observe the appended queue item via cross-instance sync
  const statusOnB = await wsB1.waitFor('NEW_STATUS', m => m.roomStatus?.queue?.items?.length === 2, startB, 5000)
  assert.equal(statusOnB.roomStatus.queue.items.length, 2)
  assert.equal(statusOnB.roomStatus.queue.items[0].id, 'manual-0')
  wsA1.close()
  wsB1.close()

  // ==================== 2. Mid-Flight Mutation & Fault Tolerance Suite ====================
  // 2a. Manual insert during DJ wait -> DJ discards stale result, manual song preserved
  const u2 = await makeUsers('race')
  const { roomId: r2, bobGuestId } = await makeRoom(nodeA.port, u2)
  const wsOwner = await connectWs(nodeA.port, r2, 'Owner', u2.owner.legacyId)
  const wsBob = await connectWs(nodeB.port, r2, 'Bob', u2.bob.legacyId)
  await req(nodeA.port, `/api/dj/rooms/${r2}/toggle`, { token: u2.owner.token, body: { enabled: true, targetBuffer: 2 } })

  const pInsert = req(nodeA.port, `/api/dj/rooms/${r2}/tick`, { token: u2.owner.token, body: { simulateDelayMs: 300, autoRetryOnContextShift: false } })
  await delay(90)
  wsBob.send('APPEND_QUEUE', {
    items: [{ id: 'manual-bob-ws', sourceType: 'audio', title: 'Bob Manual Pick', artist: 'Bob', audioUrl: 'https://example.invalid/bob.mp3' }]
  })
  await wsOwner.waitFor('NEW_STATUS', m => m.roomStatus?.queue?.items?.some(i => i.id === 'manual-bob-ws'), 0, 5000)
  const resInsert = (await pInsert).json.data
  assert.equal(resInsert.appended, false)
  assert.equal(resInsert.outcomeCode, 'QUEUE_CHANGED')

  // 2b. Member leave during DJ wait -> MEMBERS_CHANGED
  const pLeave = req(nodeA.port, `/api/dj/rooms/${r2}/tick`, { token: u2.owner.token, body: { simulateDelayMs: 300, autoRetryOnContextShift: false } })
  await delay(90)
  await req(nodeB.port, '/api/room-operate', { body: { operateType: 'LEAVE', roomId: r2, nickName: 'Carol', 'x-pt-local-id': u2.carol.legacyId, 'x-pt-stamp': Date.now() } })
  const resLeave = (await pLeave).json.data
  assert.equal(resLeave.appended, false)
  assert.equal(resLeave.outcomeCode, 'MEMBERS_CHANGED')

  // 2c. Preference change during DJ wait -> PREFERENCES_CHANGED
  const pPref = req(nodeA.port, `/api/dj/rooms/${r2}/tick`, { token: u2.owner.token, body: { simulateDelayMs: 300, autoRetryOnContextShift: false } })
  await delay(90)
  await req(nodeB.port, '/api/recommend/profile', { method: 'PUT', token: u2.bob.token, body: { explicitTags: ['folk', 'acoustic'], preferInstrumental: 'VOCAL' } })
  const resPref = (await pPref).json.data
  assert.equal(resPref.appended, false)
  assert.equal(resPref.outcomeCode, 'PREFERENCES_CHANGED')

  // 2d. Grant expiry during DJ wait -> GRANTS_CHANGED
  const uGrant = await makeUsers('grant')
  const fullSelfHosted = [
    { id: 'sh-0', recordingId: 'rec-midnight-rain-studio', sourceType: 'self_hosted', title: 'Midnight Rain', artist: 'Q', audioUrl: 'https://example.invalid/0.mp3' },
    { id: 'sh-1', recordingId: 'rec-midnight-rain-live', sourceType: 'self_hosted', title: 'Midnight Rain Live', artist: 'Q', audioUrl: 'https://example.invalid/1.mp3' },
    { id: 'sh-2', recordingId: 'rec-quiet-harbor', sourceType: 'self_hosted', title: 'Quiet Harbor', artist: 'N', audioUrl: 'https://example.invalid/2.mp3' },
    { id: 'sh-3', recordingId: 'rec-neon-terminal', sourceType: 'self_hosted', title: 'Neon Terminal', artist: 'C', audioUrl: 'https://example.invalid/3.mp3' },
    { id: 'sh-4', recordingId: 'rec-ivory-nocturne', sourceType: 'self_hosted', title: 'Ivory Nocturne', artist: 'K', audioUrl: 'https://example.invalid/4.mp3' },
    { id: 'sh-5', recordingId: 'rec-lantern-guitar', sourceType: 'self_hosted', title: 'Lantern Drift', artist: 'W', audioUrl: 'https://example.invalid/5.mp3' }
  ]
  const { roomId: rGrant } = await makeRoom(nodeA.port, uGrant, fullSelfHosted)
  const wsGrant = await connectWs(nodeA.port, rGrant, 'Owner', uGrant.owner.legacyId)
  // Jump to last track so remainingAfterCurrent === 0
  wsGrant.send('SET_QUEUE_INDEX', { index: 5, itemId: 'sh-5' })
  await wsGrant.waitFor('NEW_STATUS', m => m.roomStatus?.currentIndex === 5, 0, 5000)
  for (const usr of [uGrant.owner, uGrant.bob, uGrant.carol]) {
    await req(nodeA.port, '/api/catalog/grants/netease', { token: usr.token, body: { status: 'AUTHORIZED', entitlement: 'FULL', ttlMs: 60000 } })
  }
  await req(nodeA.port, `/api/dj/rooms/${rGrant}/toggle`, { token: uGrant.owner.token, body: { enabled: true, targetBuffer: 2 } })
  const pGrant = req(nodeA.port, `/api/dj/rooms/${rGrant}/tick`, { token: uGrant.owner.token, body: { simulateDelayMs: 300, autoRetryOnContextShift: false } })
  await delay(90)
  await req(nodeB.port, '/api/catalog/grants/netease', { token: uGrant.carol.token, body: { status: 'EXPIRED', entitlement: 'FULL', ttlMs: -1000 } })
  const resGrant = (await pGrant).json.data
  assert.equal(resGrant.appended, false)
  assert.equal(resGrant.outcomeCode, 'GRANTS_CHANGED')
  wsGrant.close()

  // 2e. Owner transfer during DJ wait -> DJ auto-disabled, late task discarded
  const pTransfer = req(nodeA.port, `/api/dj/rooms/${r2}/tick`, { token: u2.owner.token, body: { simulateDelayMs: 300, autoRetryOnContextShift: false } })
  await delay(90)
  const tr = await req(nodeA.port, '/api/room-operate', {
    body: { operateType: 'TRANSFER_OWNER', roomId: r2, nickName: 'Owner', targetGuestId: bobGuestId, 'x-pt-local-id': u2.owner.legacyId, 'x-pt-stamp': Date.now() }
  })
  assert.equal(tr.json.code, '0000')
  const resTransfer = (await pTransfer).json.data
  assert.equal(resTransfer.appended, false)
  assert.equal((await req(nodeA.port, `/api/dj/rooms/${r2}?clientId=${u2.bob.legacyId}`, { method: 'GET', token: u2.bob.token })).json.data.enabled, false)

  // 2f. Model outage pauses DJ while manual skip continues working cleanly on both clients
  await req(nodeB.port, `/api/dj/rooms/${r2}/toggle`, { token: u2.bob.token, body: { enabled: true, targetBuffer: 2 } })
  const resOutage = (await req(nodeB.port, `/api/dj/rooms/${r2}/tick`, { token: u2.bob.token, body: { simulateModelUnavailable: true } })).json.data
  assert.equal(resOutage.appended, false)
  assert.equal(resOutage.outcomeCode, 'PAUSED_MODEL_UNAVAILABLE')

  const ownerSkipMark = wsOwner.messages.length
  wsBob.send('QUEUE_SKIP_CURRENT')
  const skippedStatus = await wsOwner.waitFor('NEW_STATUS', m => m.roomStatus?.currentItemId === 'manual-bob-ws', ownerSkipMark, 5000)
  assert.equal(skippedStatus.roomStatus.currentItemId, 'manual-bob-ws')
  wsOwner.close()
  wsBob.close()

  // ==================== 3. Manual Skip P95 Benchmark (5 Alternating Rounds: DJ OFF vs DJ ON) ====================
  const benchNode = await startJavaInstance({ label: 'dj-bench', pgPort, workDir, storageDir, schedulerEnabled: true, pollMs: 300 })
  instances.push(benchNode)

  async function runSkipRound(djOn) {
    const u = await makeUsers(djOn ? 'on' : 'off')
    const baseItems = []
    for (let i = 0; i < 30; i++) {
      baseItems.push({
        id: `track-${i}`, recordingId: i === 0 ? 'rec-midnight-rain-studio' : '',
        sourceType: 'audio', title: `Manual Track ${i}`, artist: 'Bench', audioUrl: `https://example.invalid/m${i}.mp3`
      })
    }
    const { roomId } = await makeRoom(benchNode.port, u, baseItems)
    const ws = await connectWs(benchNode.port, roomId, 'Owner', u.owner.legacyId)
    if (djOn) {
      await req(benchNode.port, `/api/dj/rooms/${roomId}/toggle`, { token: u.owner.token, body: { enabled: true, targetBuffer: 2 } })
    }

    // Warmup 5 manual skips
    for (let w = 1; w <= 5; w++) {
      const mark = ws.messages.length
      ws.send('QUEUE_SKIP_CURRENT')
      await ws.waitFor('NEW_STATUS', m => m.roomStatus?.currentIndex === w, mark, 5000)
    }

    // Measure 20 timed manual skips (+ verify a manual insert during DJ ON is never lost)
    const latencies = []
    let latestQueueIds = []
    for (let i = 6; i < 26; i++) {
      const mark = ws.messages.length
      const t0 = performance.now()
      ws.send('QUEUE_SKIP_CURRENT')
      const msg = await ws.waitFor('NEW_STATUS', m => m.roomStatus?.currentIndex === i, mark, 5000)
      latencies.push(performance.now() - t0)
      latestQueueIds = msg.roomStatus.queue.items.map(x => x.id)
    }

    // Append 1 explicit manual song near the end of the round and ensure it is never lost
    const insMark = ws.messages.length
    ws.send('APPEND_QUEUE', { items: [{ id: 'manual-guard-track', sourceType: 'audio', title: 'Guard', artist: 'User', audioUrl: 'https://example.invalid/g.mp3' }] })
    const afterIns = await ws.waitFor('NEW_STATUS', m => m.roomStatus?.queue?.items?.some(x => x.id === 'manual-guard-track'), insMark, 5000)
    if (djOn) await delay(350) // Let active DJ scheduler poll once more
    const finalItems = afterIns.roomStatus.queue.items.map(x => x.id)
    const lostManual = baseItems.filter(b => !finalItems.includes(b.id)).length + (finalItems.includes('manual-guard-track') ? 0 : 1)

    if (djOn) {
      await req(benchNode.port, `/api/dj/rooms/${roomId}/toggle`, { token: u.owner.token, body: { enabled: false } })
    }
    ws.close()
    latencies.sort((a, b) => a - b)
    return {
      mode: djOn ? 'DJ_ON' : 'DJ_OFF',
      skips: latencies.length,
      lostManual,
      p50: Number(pct(latencies, 50).toFixed(2)),
      p95: Number(pct(latencies, 95).toFixed(2)),
      max: Number(latencies[latencies.length - 1].toFixed(2))
    }
  }

  const rounds = []
  for (let r = 1; r <= 5; r++) {
    const firstOn = r % 2 === 0
    const a = await runSkipRound(firstOn)
    const b = await runSkipRound(!firstOn)
    rounds.push({ round: r, order: firstOn ? 'DJ_ON_FIRST' : 'DJ_OFF_FIRST', results: [a, b] })
  }

  const offP95s = rounds.flatMap(r => r.results).filter(x => x.mode === 'DJ_OFF').map(x => x.p95)
  const onP95s = rounds.flatMap(r => r.results).filter(x => x.mode === 'DJ_ON').map(x => x.p95)
  const totalLostManual = rounds.flatMap(r => r.results).reduce((acc, x) => acc + x.lostManual, 0)
  const medianOffP95 = Number(median(offP95s).toFixed(2))
  const medianOnP95 = Number(median(onP95s).toFixed(2))
  const p95Ratio = Number((medianOnP95 / Math.max(0.01, medianOffP95)).toFixed(3))

  assert.equal(totalLostManual, 0, 'Manual songs must never be lost under AI DJ')
  assert.ok(p95Ratio <= 1.20, `Manual skip P95 regression ${p95Ratio}x exceeded 1.20x threshold`)

  console.log('DJ_EVAL_REPORT ' + JSON.stringify({
    dualInstanceLeaseSingleAppend: true,
    midFlightGuardsVerified: ['QUEUE_CHANGED', 'MEMBERS_CHANGED', 'PREFERENCES_CHANGED', 'GRANTS_CHANGED', 'OWNER_TRANSFER_DISABLE', 'PAUSED_MODEL_UNAVAILABLE_MANUAL_SKIP_OK'],
    manualSkipBenchmark: {
      rounds: 5,
      skipsPerModePerRound: 20,
      totalLostManual,
      djOffP95Ms: { values: offP95s, median: medianOffP95 },
      djOnP95Ms: { values: onP95s, median: medianOnP95 },
      p95Ratio,
      thresholdRatioMax: 1.20,
      rawRounds: rounds
    }
  }))
  console.log('PASS 06 AI DJ dual-instance, race replay & manual skip P95 verified')
} finally {
  for (const inst of instances) {
    try { await inst.stop() } catch {}
  }
  if (pgStarted) {
    try { execFileSync(pgTool('pg_ctl'), ['-D', pgData, '-m', 'fast', 'stop'], { stdio: 'ignore' }) } catch {}
  }
  await rm(workDir, { recursive: true, force: true })
}
