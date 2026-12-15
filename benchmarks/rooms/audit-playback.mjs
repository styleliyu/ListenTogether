// Java-only contract probe. Replay the current player's GET and the catalog's per-session flow separately.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'

const jar = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
const dir = await mkdtemp(join(tmpdir(), 'listen-audit-player-'))
const app = spawn('java', ['-Djava.io.tmpdir=' + dir, '-jar', jar, '--server.address=127.0.0.1',
  '--server.port=0', '--app.dj.scheduler-enabled=false', '--app.agent.mode=local',
  '--app.catalog.storage-dir=' + join(dir, 'catalog'), '--spring.datasource.url=jdbc:h2:mem:player;MODE=PostgreSQL'], {
  cwd: dir, stdio: ['ignore', 'pipe', 'inherit'],
  env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: dir, TEMP: dir }
})
const closed = new Promise(resolve => app.once('close', resolve))
const lines = createInterface({ input: app.stdout })
const timer = setTimeout(() => app.kill(), 45000)
try {
  const port = await Promise.race([
    once(app, 'error').then(([error]) => { throw error }),
    closed.then(() => { throw new Error('Java exited before startup') }),
    new Promise(resolve => lines.on('line', line => {
      const match = line.match(/Tomcat started on port (\d+) /)
      if (match) resolve(match[1])
    }))
  ])
  const origin = 'http://127.0.0.1:' + port
  const localId = randomUUID()
  const identity = { nickName: 'owner', 'x-pt-local-id': localId }
  let token
  async function local(path, init) {
    const url = new URL(path, origin)
    assert.equal(url.origin, origin)
    return fetch(url, { ...init, redirect: 'error', signal: AbortSignal.timeout(5000) })
  }
  async function post(path, body) {
    const headers = { 'content-type': 'application/json' }
    if (token) headers.authorization = 'Bearer ' + token
    const res = await local('/api/' + path, { method: 'POST', headers, body: JSON.stringify(body) })
    assert.equal(res.status, 200, path)
    const json = await res.json()
    assert.equal(json.code, '0000', path)
    return json.data
  }
  token = (await post('auth/session', { nickName: 'owner', legacyLocalId: localId })).token
  const room = (operateType, fields) => post('room-operate', { ...identity, operateType, ...fields })
  const { roomId } = await room('CREATE', {
    roomData: { infoType: 'podcast', title: 'manual', audioUrl: 'https://example.invalid/manual.mp3' }
  })
  await room('ENTER', { roomId })
  const plan = await post('agent/preview', { ...identity, roomId, prompt: '来1首夜间写代码的纯音乐' })
  const confirmation = await post('agent/plans/' + plan.planId + '/confirm', { ...identity, requestId: plan.requestId })
  assert.equal(confirmation.addedCount, 1)
  const dj = 'dj/rooms/' + roomId
  await post(dj + '/toggle', { enabled: true, targetBuffer: 3 })
  const tick = await post(dj + '/tick', {})
  assert.equal(tick.appended, true)
  const { queue } = await room('HEARTBEAT', { roomId })
  assert.equal(queue.items.length, 3)
  const report = {}
  for (const [label, index, item] of [['agent', 1, queue.items[1]], ['dj', 2, queue.items[2]]]) {
    assert.ok(item.recordingId)
    const direct = item.audioUrl ? await local(item.audioUrl) : null
    const playback = await post('catalog/recordings/' + item.recordingId + '/playback', {})
    const stream = await local(playback.streamUrl, { headers: { authorization: 'Bearer ' + token, range: 'bytes=0-3' } })
    const magic = Buffer.from(await stream.arrayBuffer()).toString('ascii')
    report[label] = {
      directGet: direct?.status ?? 'empty',
      ticketRange: stream.status,
      magic,
      personalStreamOk: stream.status === 206 && magic === 'RIFF',
      queueIndex: index,
    }
    assert.equal(stream.status, 206)
    assert.equal(magic, 'RIFF')
  }
  const time = await local('/api/pt-service', { method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ operate: 'TIME' }) })
  const timeJson = time.ok ? await time.json() : null
  report.timeSync = time.status
  report.timeSyncStampOk = Boolean(time.ok && timeJson?.code === '0000' && typeof timeJson?.data?.stamp === 'number')
  console.log(JSON.stringify(report))
  if ([report.agent, report.dj].some(item => !item.personalStreamOk) || !report.timeSyncStampOk) process.exitCode = 1
} finally {
  clearTimeout(timer)
  app.kill()
  await closed
  await rm(dir, { recursive: true, force: true, maxRetries: 3 })
}
