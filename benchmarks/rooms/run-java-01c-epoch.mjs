// 01c counterpart carrying valid server session + memberGeneration + playEpoch + fromItemId.
// Keeps the original benchmarks/rooms/run-java-01c.mjs untouched as a legacy comparison.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const jar = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
await access(jar)
const dir = await mkdtemp(join(tmpdir(), 'listen-01c-epoch-java-'))
const child = spawn('java', [
  '-Djava.io.tmpdir=' + dir, '-jar', jar, '--server.port=0', '--server.address=127.0.0.1',
  '--spring.datasource.url=jdbc:h2:mem:contract01cepoch;MODE=PostgreSQL;DB_CLOSE_DELAY=-1'
], {
  cwd: dir, stdio: ['ignore', 'pipe', 'inherit'],
  env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: dir, TEMP: dir }
})

const exited = new Promise(resolve => child.once('close', resolve))
const lines = createInterface({ input: child.stdout })
const output = []

function track(id, title) {
  return { id, sourceType: 'audio', title, artist: 'artist-' + id, audioUrl: 'https://example.invalid/' + id + '.mp3' }
}

try {
  const port = await new Promise((resolve, reject) => {
    child.once('error', reject)
    lines.on('close', () => reject(new Error('Java exited before startup')))
    const timer = setTimeout(() => reject(new Error('Java startup timed out')), 30000)
    timer.unref()
    lines.on('line', line => {
      output.push(line)
      const match = line.match(/Tomcat started on port (\d+) /)
      if (match) { clearTimeout(timer); resolve(Number(match[1])) }
    })
  })

  const host = '127.0.0.1:' + port
  const ids = { owner: randomUUID(), member: randomUUID() }
  const sessions = {}
  const gens = {}
  let roomId
  const clients = []

  async function issueSession(user) {
    const res = await fetch(`http://${host}/api/auth/session`, {
      method: 'POST', headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ nickName: user, legacyLocalId: ids[user] })
    })
    assert.equal(res.status, 200)
    const body = await res.json()
    assert.equal(body.code, '0000')
    sessions[user] = body.data.token
  }

  async function post(user, operateType, extra = {}, expected = '0000') {
    const res = await fetch(`http://${host}/api/room-operate`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', authorization: 'Bearer ' + sessions[user] },
      body: JSON.stringify({
        nickName: user, operateType, roomId,
        'x-pt-local-id': ids[user], 'x-pt-stamp': Date.now(),
        ...(gens[user] ? { memberGeneration: gens[user] } : {}),
        ...extra
      })
    })
    assert.equal(res.status, 200)
    const body = await res.json()
    assert.equal(body.code, expected, user + ' ' + operateType)
    return body.data
  }

  async function connect(user) {
    const ws = new WebSocket(`ws://${host}/ws`)
    const messages = []
    const send = (op, extra = {}) => ws.send(JSON.stringify({
      operateType: op, roomId, nickName: user, 'x-pt-local-id': ids[user], 'x-pt-stamp': Date.now(), ...extra
    }))
    ws.onmessage = ({ data }) => messages.push(JSON.parse(data))
    async function waitFor(type, match = () => true, start = 0) {
      const end = performance.now() + 3000
      while (performance.now() < end) {
        const msg = messages.find((m, i) => i >= start && m.responseType === type && match(m))
        if (msg) return msg
        await delay(10)
      }
      throw new Error(user + ' timeout waiting for ' + type)
    }
    async function heartbeat() {
      const s = messages.length
      send('HEARTBEAT')
      await waitFor('HEARTBEAT', () => true, s)
    }
    const client = { ws, messages, send, waitFor, heartbeat }
    clients.push(client)
    await waitFor('CONNECTED')
    send('FIRST_SEND', { sessionToken: sessions[user], memberGeneration: gens[user] })
    client.initialStatus = (await waitFor('NEW_STATUS')).roomStatus
    client.initialChat = (await waitFor('CHAT_HISTORY')).chatMessages
    await waitFor('ROOM_NOTICE_HISTORY')
    return client
  }

  try {
    await issueSession('owner')
    await issueSession('member')

    const created = await post('owner', 'CREATE', {
      roomName: 'epoch-room',
      roomData: {
        infoType: 'podcast', audioUrl: 'https://example.invalid/t1.mp3', title: 'Track 1',
        queue: { items: [track('t1', 'Track 1'), track('t2', 'Track 2'), track('t3', 'Track 3')], currentIndex: 0, playMode: 'sequence' }
      }
    })
    roomId = created.roomId
    assert.equal(created.playEpoch, 1)

    const ownerEnter = await post('owner', 'ENTER')
    const memberEnter = await post('member', 'ENTER')
    gens.owner = ownerEnter.memberGeneration
    gens.member = memberEnter.memberGeneration

    const wsO = await connect('owner')
    const wsM = await connect('member')
    assert.equal(wsO.initialStatus.playEpoch, 1)

    // Switch 0 -> 1 (playEpoch = 2)
    let sO = wsO.messages.length, sM = wsM.messages.length
    wsO.send('SET_QUEUE_INDEX', { index: 1 })
    let epoch = 0
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.currentItemId === 't2', s)
      assert.equal(m.roomStatus.playEpoch, 2)
      epoch = m.roomStatus.playEpoch
    }

    // Stale playEpoch=1 SET_PLAYER and ADVANCE_QUEUE must be rejected
    const beforeStale = wsO.messages.length
    wsM.send('SET_PLAYER', { playStatus: 'PAUSED', speedRate: '1', contentStamp: 9999, playEpoch: 1, itemId: 't1' })
    wsM.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 1, playEpoch: 1, fromItemId: 't2' })
    await wsO.heartbeat()
    assert.equal(wsO.messages.slice(beforeStale).filter(m => m.responseType === 'NEW_STATUS').length, 0)

    // Valid playEpoch=2 auto-advance succeeds -> moves to t3 (playEpoch = 3)
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 1, playEpoch: epoch, fromItemId: 't2' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.currentItemId === 't3', s)
      assert.equal(m.roomStatus.playEpoch, 3)
      epoch = m.roomStatus.playEpoch
    }

    // Single-loop with current playEpoch=3 restarts t3 (playEpoch = 4)
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('SET_PLAY_MODE', { playMode: 'single' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      await c.waitFor('NEW_STATUS', x => x.roomStatus.playMode === 'single', s)
    }
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 2, playEpoch: epoch, fromItemId: 't3' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.currentItemId === 't3' && x.roomStatus.playEpoch === 4, s)
      assert.equal(m.roomStatus.contentStamp, 0)
    }

    console.log('PASS 01c-epoch Java (authenticated session + playEpoch + stale rejection)')
  } finally {
    for (const { ws } of clients) {
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) ws.close()
    }
  }
} finally {
  child.kill()
  await exited
  await rm(dir, { recursive: true, force: true, maxRetries: 3 })
}
