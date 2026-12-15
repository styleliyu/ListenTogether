import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'

const PG_BIN = process.env.PG_BIN || 'D:\\Tools\\PostgreSQL\\bin'
const ROUNDS = 5
const ROOM_COUNT = 20
const ITERS_PER_ROOM = 15 // 15 * (HEARTBEAT + SET_ROOM_NAME) = 30 req/room => 600 req/round
const HOST = '127.0.0.1'

async function freePort() {
  const srv = createServer().listen(0, HOST)
  await once(srv, 'listening')
  const { port } = srv.address()
  srv.close()
  await once(srv, 'close')
  return port
}

function pgTool(name) {
  return join(PG_BIN, name + '.exe')
}

function percentile(sorted, p) {
  if (!sorted.length) return 0
  const idx = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)
  return sorted[idx]
}

function median(values) {
  const s = [...values].sort((a, b) => a - b)
  const mid = Math.floor(s.length / 2)
  return s.length % 2 ? s[mid] : (s[mid - 1] + s[mid]) / 2
}

async function postOp(port, payload) {
  const t0 = performance.now()
  const res = await fetch('http://' + HOST + ':' + port + '/api/room-operate', {
    method: 'POST', redirect: 'error', signal: AbortSignal.timeout(5000),
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(payload)
  })
  const elapsed = performance.now() - t0
  if (res.status !== 200) return { ok: false, elapsed, reason: 'HTTP ' + res.status }
  const json = await res.json()
  return { ok: json.code === '0000', elapsed, data: json.data, reason: json.code }
}

async function runWorkload(port) {
  const rooms = []
  // Seed 20 rooms with 2 members each
  for (let i = 0; i < ROOM_COUNT; i++) {
    const ownerId = randomUUID()
    const memberId = randomUUID()
    const createRes = await postOp(port, {
      operateType: 'CREATE', nickName: 'owner-' + i, roomName: 'r-' + i,
      roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/bench-' + i + '.mp3' },
      'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now()
    })
    assert.ok(createRes.ok && createRes.data?.roomId, 'seed CREATE failed: ' + createRes.reason)
    const roomId = createRes.data.roomId
    const e1 = await postOp(port, { operateType: 'ENTER', roomId, nickName: 'owner-' + i, 'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now() })
    const e2 = await postOp(port, { operateType: 'ENTER', roomId, nickName: 'member-' + i, 'x-pt-local-id': memberId, 'x-pt-stamp': Date.now() })
    assert.ok(e1.ok && e2.ok, 'seed ENTER failed')
    rooms.push({ roomId, ownerId, memberId, idx: i })
  }

  // Warmup: 1 heartbeat + 1 rename per room
  await Promise.all(rooms.map(async r => {
    const w1 = await postOp(port, { operateType: 'HEARTBEAT', roomId: r.roomId, nickName: 'member-' + r.idx, 'x-pt-local-id': r.memberId, 'x-pt-stamp': Date.now() })
    const w2 = await postOp(port, { operateType: 'SET_ROOM_NAME', roomId: r.roomId, nickName: 'owner-' + r.idx, roomName: 'warm-' + r.idx, 'x-pt-local-id': r.ownerId, 'x-pt-stamp': Date.now() })
    assert.ok(w1.ok && w2.ok, 'warmup failed')
  }))

  // Timed concurrent replay: 20 rooms in parallel
  const latencies = []
  let errors = 0
  const startAll = performance.now()
  await Promise.all(rooms.map(async r => {
    for (let k = 0; k < ITERS_PER_ROOM; k++) {
      const hb = await postOp(port, {
        operateType: 'HEARTBEAT', roomId: r.roomId, nickName: 'member-' + r.idx,
        'x-pt-local-id': r.memberId, 'x-pt-stamp': Date.now()
      })
      latencies.push(hb.elapsed)
      if (!hb.ok) errors++

      const rn = await postOp(port, {
        operateType: 'SET_ROOM_NAME', roomId: r.roomId, nickName: 'owner-' + r.idx,
        roomName: 'r' + r.idx + '-n' + k, 'x-pt-local-id': r.ownerId, 'x-pt-stamp': Date.now()
      })
      latencies.push(rn.elapsed)
      if (!rn.ok) errors++
    }
  }))
  const totalMs = performance.now() - startAll
  latencies.sort((a, b) => a - b)
  return {
    requests: latencies.length,
    errors,
    totalMs: Number(totalMs.toFixed(1)),
    rps: Number(((latencies.length / totalMs) * 1000).toFixed(1)),
    p50: Number(percentile(latencies, 50).toFixed(2)),
    p95: Number(percentile(latencies, 95).toFixed(2)),
    p99: Number(percentile(latencies, 99).toFixed(2)),
    max: Number(latencies[latencies.length - 1].toFixed(2))
  }
}

async function startNode(pgPort, dbName, workDir) {
  const port = await freePort()
  const child = spawn(process.execPath, ['--import', 'tsx', 'src/index.ts'], {
    cwd: new URL('../../server/', import.meta.url),
    stdio: ['ignore', 'pipe', 'inherit'],
    env: {
      PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: workDir, TEMP: workDir, TMPDIR: workDir,
      DOTENV_CONFIG_PATH: join(workDir, 'empty.env'), HOST, PORT: String(port),
      DATABASE_PROVIDER: 'postgres',
      DATABASE_URL: 'postgres://postgres@127.0.0.1:' + pgPort + '/' + dbName,
      PG_POOL_MAX: '10',
      UPLOAD_DIR: join(workDir, 'uploads'),
      NETEASE_OPENAPI_ENABLED: 'false', QQ_MUSIC_COOKIE_FILE: join(workDir, 'no-cookie')
    }
  })
  const exited = once(child, 'close')
  const lines = createInterface({ input: child.stdout })
  await new Promise((resolve, reject) => {
    const seen = new Set()
    lines.on('line', line => {
      seen.add(line)
      if (seen.has('podcast-together API listening on http://' + HOST + ':' + port)) resolve()
    })
    lines.on('close', () => reject(new Error('Node exited before startup')))
    AbortSignal.timeout(20000).onabort = () => reject(new Error('Node startup timeout'))
  })
  const health = await fetch('http://' + HOST + ':' + port + '/health', { signal: AbortSignal.timeout(3000) })
  assert.equal(health.status, 200)
  const hJson = await health.json()
  assert.equal(hJson.data.databaseProvider, 'postgres')
  return { port, pid: child.pid, stop: async () => { child.kill(); await exited } }
}

async function startJava(pgPort, dbName, workDir) {
  const jar = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
  await access(jar)
  const child = spawn('java', [
    '-Djava.io.tmpdir=' + workDir, '-jar', jar,
    '--server.port=0', '--server.address=' + HOST,
    '--spring.datasource.url=jdbc:postgresql://127.0.0.1:' + pgPort + '/' + dbName,
    '--spring.datasource.username=postgres',
    '--spring.datasource.password=',
    '--spring.datasource.hikari.maximum-pool-size=10'
  ], {
    cwd: workDir, stdio: ['ignore', 'pipe', 'inherit'],
    env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: workDir, TEMP: workDir }
  })
  const exited = new Promise(resolve => child.once('close', resolve))
  const lines = createInterface({ input: child.stdout })
  const port = await new Promise((resolve, reject) => {
    child.once('error', reject)
    lines.on('close', () => reject(new Error('Java exited before startup')))
    const timer = setTimeout(() => reject(new Error('Java startup timeout')), 30000)
    timer.unref()
    lines.on('line', line => {
      const m = line.match(/Tomcat started on port (\d+) /)
      if (m) { clearTimeout(timer); resolve(Number(m[1])) }
    })
  })
  const health = await fetch('http://' + HOST + ':' + port + '/health', { signal: AbortSignal.timeout(3000) })
  assert.equal(health.status, 200)
  return { port, pid: child.pid, stop: async () => { child.kill(); await exited } }
}

function resetDb(pgPort, dbName) {
  const psql = pgTool('psql')
  const env = { ...process.env, PGHOST: HOST, PGPORT: String(pgPort), PGUSER: 'postgres' }
  execFileSync(psql, ['-d', 'postgres', '-v', 'ON_ERROR_STOP=1', '-c', 'DROP DATABASE IF EXISTS ' + dbName], { env, stdio: 'pipe' })
  execFileSync(psql, ['-d', 'postgres', '-v', 'ON_ERROR_STOP=1', '-c', 'CREATE DATABASE ' + dbName], { env, stdio: 'pipe' })
}

const workDir = await mkdtemp(join(tmpdir(), 'listen-01d-pg-'))
const pgData = join(workDir, 'pgdata')
const pgLog = join(workDir, 'pg.log')
const pgPort = await freePort()
let pgStarted = false

try {
  execFileSync(pgTool('initdb'), ['-D', pgData, '-U', 'postgres', '-A', 'trust', '--encoding=UTF8', '--locale=C'], { stdio: 'ignore' })
  execFileSync(pgTool('pg_ctl'), ['-D', pgData, '-l', pgLog, '-o', `-h ${HOST} -p ${pgPort}`, 'start'], { stdio: 'ignore' })
  pgStarted = true
  const pgVer = execFileSync(pgTool('psql'), ['-h', HOST, '-p', String(pgPort), '-U', 'postgres', '-d', 'postgres', '-tAc', 'SELECT version()'], { encoding: 'utf8' }).trim()
  console.log('PG_READY port=' + pgPort + ' version=' + pgVer.split(',')[0])

  const nodeRuns = []
  const javaRuns = []

  for (let round = 1; round <= ROUNDS; round++) {
    const order = round % 2 === 1 ? ['node', 'java'] : ['java', 'node']
    for (const target of order) {
      const dbName = target === 'node' ? 'bench_node' : 'bench_java'
      resetDb(pgPort, dbName)
      const srv = target === 'node'
        ? await startNode(pgPort, dbName, workDir)
        : await startJava(pgPort, dbName, workDir)
      try {
        const stats = await runWorkload(srv.port)
        const record = { round, target, pid: srv.pid, ...stats }
        if (target === 'node') nodeRuns.push(record)
        else javaRuns.push(record)
        console.log(`ROUND ${round} ${target.padEnd(4)} req=${stats.requests} err=${stats.errors} p50=${stats.p50}ms p95=${stats.p95}ms p99=${stats.p99}ms max=${stats.max}ms rps=${stats.rps}`)
      } finally {
        await srv.stop()
      }
    }
  }

  const nodeP95s = nodeRuns.map(r => r.p95)
  const javaP95s = javaRuns.map(r => r.p95)
  const nodeP50s = nodeRuns.map(r => r.p50)
  const javaP50s = javaRuns.map(r => r.p50)
  const totalErrors = [...nodeRuns, ...javaRuns].reduce((s, r) => s + r.errors, 0)
  const nodeP95Med = Number(median(nodeP95s).toFixed(2))
  const javaP95Med = Number(median(javaP95s).toFixed(2))
  const ratio = Number((javaP95Med / nodeP95Med).toFixed(3))

  console.log('SUMMARY', JSON.stringify({
    rounds: ROUNDS, rooms: ROOM_COUNT, reqPerRound: ROOM_COUNT * ITERS_PER_ROOM * 2,
    totalErrors,
    node: { p50Median: Number(median(nodeP50s).toFixed(2)), p95Median: nodeP95Med, p95Min: Math.min(...nodeP95s), p95Max: Math.max(...nodeP95s) },
    java: { p50Median: Number(median(javaP50s).toFixed(2)), p95Median: javaP95Med, p95Min: Math.min(...javaP95s), p95Max: Math.max(...javaP95s) },
    javaToNodeP95Ratio: ratio,
    thresholdMaxRatio: 1.2,
    pass: totalErrors === 0 && ratio <= 1.2
  }))
  assert.equal(totalErrors, 0, 'Errors must be zero')
  assert.ok(ratio <= 1.2, `Java P95 median (${javaP95Med}ms) exceeded 1.2x Node (${nodeP95Med}ms), ratio=${ratio}`)
} finally {
  if (pgStarted) {
    try { execFileSync(pgTool('pg_ctl'), ['-D', pgData, '-m', 'fast', 'stop'], { stdio: 'pipe' }) } catch {}
  }
  await rm(workDir, { recursive: true, force: true, maxRetries: 5 })
}
console.log('PASS 01d PostgreSQL benchmark, isolated PG 16 and temp data cleaned up')
