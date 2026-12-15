import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { createFollowSyncGuard } from '../../src/hooks/followSyncGuard.ts'

const jar = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
await access(jar)
const dir = await mkdtemp(join(tmpdir(), 'listen-02b-java-'))
const child = spawn('java', [
  '-Djava.io.tmpdir=' + dir, '-jar', jar, '--server.port=0', '--server.address=127.0.0.1',
  '--spring.datasource.url=jdbc:h2:mem:stage02b;MODE=PostgreSQL;DB_CLOSE_DELAY=-1',
  '--app.catalog.storage-dir=' + join(dir, 'catalog')
], {
  cwd: dir, stdio: ['ignore', 'pipe', 'inherit'],
  env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: dir, TEMP: dir }
})

const exited = new Promise(resolve => child.once('close', resolve))
const lines = createInterface({ input: child.stdout })

async function postRoom(port, body) {
  const res = await fetch('http://127.0.0.1:' + port + '/api/room-operate', {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify(body), signal: AbortSignal.timeout(4000)
  })
  assert.equal(res.status, 200)
  return res.json()
}

async function connectWs(port, roomId, clientId) {
  const ws = new WebSocket('ws://127.0.0.1:' + port + '/ws')
  const messages = []
  ws.onmessage = ({ data }) => messages.push(JSON.parse(data))
  const send = (op, extra = {}) => ws.send(JSON.stringify({
    operateType: op, roomId, 'x-pt-local-id': clientId, 'x-pt-stamp': Date.now(), ...extra
  }))
  async function waitFor(type, match = () => true, start = 0) {
    const end = performance.now() + 3000
    while (performance.now() < end) {
      const m = messages.find((x, i) => i >= start && x.responseType === type && match(x))
      if (m) return m
      await delay(10)
    }
    throw new Error('Timeout waiting for ' + type)
  }
  await waitFor('CONNECTED')
  send('FIRST_SEND')
  await waitFor('ROOM_NOTICE_HISTORY')
  return { ws, messages, send, waitFor }
}

try {
  const port = await new Promise((resolve, reject) => {
    child.once('error', reject)
    lines.on('close', () => reject(new Error('Java exited early')))
    const timer = setTimeout(() => reject(new Error('Java startup timeout')), 30000)
    timer.unref()
    lines.on('line', line => {
      const m = line.match(/Tomcat started on port (\d+) /)
      if (m) { clearTimeout(timer); resolve(Number(m[1])) }
    })
  })
  console.log('Java 02b pid', child.pid, 'port', port, 'OK')

  // Two-client live scenario: Owner loses playback auth -> does NOT pause or skip room -> Member switches track -> Owner resumes & discards stale auth
  const ownerId = randomUUID()
  const memberId = randomUUID()
  const created = await postRoom(port, {
    operateType: 'CREATE', nickName: 'owner', roomName: 'auth-loss-room',
    roomData: {
      infoType: 'podcast', audioUrl: 'https://example.invalid/t1.mp3', title: 'Track 1',
      queue: {
        items: [
          { id: 't1', sourceType: 'audio', title: 'Track 1', audioUrl: 'https://example.invalid/t1.mp3' },
          { id: 't2', sourceType: 'audio', title: 'Track 2', audioUrl: 'https://example.invalid/t2.mp3' }
        ],
        currentIndex: 0, playMode: 'sequence'
      }
    },
    'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now()
  })
  const roomId = created.data.roomId
  await postRoom(port, { operateType: 'ENTER', roomId, nickName: 'owner', 'x-pt-local-id': ownerId, 'x-pt-stamp': Date.now() })
  await postRoom(port, { operateType: 'ENTER', roomId, nickName: 'member', 'x-pt-local-id': memberId, 'x-pt-stamp': Date.now() })

  const wsOwner = await connectWs(port, roomId, ownerId)
  const wsMember = await connectWs(port, roomId, memberId)
  const guard = createFollowSyncGuard('t1')

  // Both start playing t1
  const sM1 = wsMember.messages.length
  wsOwner.send('SET_PLAYER', { playStatus: 'PLAYING', speedRate: '1', contentStamp: 5000 })
  await wsMember.waitFor('NEW_STATUS', m => m.roomStatus.playStatus === 'PLAYING', sM1)

  // Simulate owner losing playback authorization on t1 with a pending report timer & local pause/ended callbacks
  let pendingCancelled = false
  let emittedDuringAuthLoss = 0
  const sM2 = wsMember.messages.length
  guard.pauseForAuthLoss('授权已过期', {
    cancelPendingReport: () => { pendingCancelled = true },
    pauseLocalPlayer: () => {
      // Simulate synchronous pause & late ended callbacks triggered when stopping local player
      if (!guard.shouldBlockLocalReport()) {
        emittedDuringAuthLoss++
        wsOwner.send('SET_PLAYER', { playStatus: 'PAUSED', speedRate: '1', contentStamp: 5100 })
      }
      if (!guard.shouldBlockLocalReport()) {
        emittedDuringAuthLoss++
        wsOwner.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 0 })
      }
    }
  })
  assert.equal(pendingCancelled, true)
  assert.equal(emittedDuringAuthLoss, 0)

  // Verify room stayed PLAYING t1 for member (no pause, no auto-advance!)
  const hbM = await postRoom(port, { operateType: 'HEARTBEAT', roomId, nickName: 'member', 'x-pt-local-id': memberId, 'x-pt-stamp': Date.now() })
  assert.equal(hbM.data.playStatus, 'PLAYING')
  assert.equal(hbM.data.currentItemId, 't1')
  assert.equal(wsMember.messages.slice(sM2).filter(m => m.responseType === 'NEW_STATUS').length, 0)
  console.log('OWNER_AUTH_LOSS member_still_playing=t1 room_disturbed=false')

  // Owner starts async resume for t1, while member switches track to t2 before old auth returns
  const staleHandle = guard.beginResumeFollowing('t1')
  const sO3 = wsOwner.messages.length
  wsMember.send('SET_QUEUE_INDEX', { index: 1 })
  const switched = await wsOwner.waitFor('NEW_STATUS', m => m.roomStatus.currentItemId === 't2', sO3)
  guard.onRemoteTrackObserved(switched.roomStatus.currentItemId)

  // Late auth response for old track t1 MUST be discarded
  assert.equal(guard.acceptResumeAuth(staleHandle, switched.roomStatus.currentItemId), false)
  assert.equal(guard.getState().followingPaused, true)

  // Fresh resume against latest room track t2 succeeds and aligns to t2
  const freshHandle = guard.beginResumeFollowing(switched.roomStatus.currentItemId)
  assert.equal(guard.acceptResumeAuth(freshHandle, switched.roomStatus.currentItemId), true)
  assert.equal(guard.getState().followingPaused, false)
  assert.equal(guard.getState().activeTrackKey, 't2')
  console.log('OWNER_RESUME stale_t1_discarded=true aligned_to=t2')

  wsOwner.ws.close()
  wsMember.ws.close()
} finally {
  child.kill()
  await exited
  await rm(dir, { recursive: true, force: true, maxRetries: 3 })
}
console.log('PASS 02b owner auth-loss & resume sync verified')
