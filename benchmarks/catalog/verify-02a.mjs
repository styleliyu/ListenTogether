import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'

const jar = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
await access(jar)
const dir = await mkdtemp(join(tmpdir(), 'listen-02a-java-'))
const storageDir = join(dir, 'catalog-files')
const child = spawn('java', [
  '-Djava.io.tmpdir=' + dir, '-jar', jar, '--server.port=0', '--server.address=127.0.0.1',
  '--spring.datasource.url=jdbc:h2:mem:catalog02a;MODE=PostgreSQL;DB_CLOSE_DELAY=-1',
  '--app.catalog.storage-dir=' + storageDir
], {
  cwd: dir, stdio: ['ignore', 'pipe', 'inherit'],
  env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: dir, TEMP: dir }
})

const exited = new Promise(resolve => child.once('close', resolve))
const lines = createInterface({ input: child.stdout })
const output = []

async function api(port, path, { method = 'GET', token, body, headers = {} } = {}) {
  const h = { ...headers }
  if (token) h.authorization = 'Bearer ' + token
  if (body !== undefined) h['content-type'] = 'application/json'
  const res = await fetch('http://127.0.0.1:' + port + path, {
    method, headers: h, body: body !== undefined ? JSON.stringify(body) : undefined,
    redirect: 'error', signal: AbortSignal.timeout(4000)
  })
  return res
}

try {
  const port = await new Promise((resolve, reject) => {
    child.once('error', reject)
    lines.on('close', () => reject(new Error('Java exited before startup')))
    const timer = setTimeout(() => reject(new Error('Java startup timeout')), 30000)
    timer.unref()
    lines.on('line', line => {
      output.push(line)
      const m = line.match(/Tomcat started on port (\d+) /)
      if (m) { clearTimeout(timer); resolve(Number(m[1])) }
    })
  })
  console.log('Java 02a pid', child.pid, 'port', port, 'H2 OK')

  // 1. Sessions & unauthenticated rejection
  const unauth = await api(port, '/api/catalog/recordings/rec-midnight-rain-studio/playback', { method: 'POST', body: {} })
  assert.equal(unauth.status, 401)

  const aliceLegacy = randomUUID()
  const bobLegacy = randomUUID()
  const aliceSession = (await (await api(port, '/api/auth/session', {
    method: 'POST', body: { nickName: 'alice', legacyLocalId: aliceLegacy }
  })).json()).data
  const bobSession = (await (await api(port, '/api/auth/session', {
    method: 'POST', body: { nickName: 'bob', legacyLocalId: bobLegacy }
  })).json()).data
  assert.ok(aliceSession.token && bobSession.token && aliceSession.userId !== bobSession.userId)
  console.log('AUTH sessions issued ok')

  // 2. Self-hosted catalog search (same title, 2 versions) + full stream + Range 206 seek
  const searchRes = (await (await api(port, '/api/catalog/search?q=Midnight+Rain', { token: aliceSession.token })).json()).data
  assert.equal(searchRes.searchableCount, 2)
  assert.equal(searchRes.myPlayableCount, 2)
  assert.deepEqual(searchRes.items.map(i => i.versionLabel).sort(), ['live', 'studio'])
  assert.ok(searchRes.items.every(i => i.ambiguousVersions === true && i.playableStatus === 'FULL'))

  const demoTicket = (await (await api(port, '/api/catalog/recordings/rec-midnight-rain-studio/playback', {
    method: 'POST', token: aliceSession.token, body: {}
  })).json()).data
  assert.ok(demoTicket.streamUrl)
  const fullStream = await api(port, demoTicket.streamUrl, { token: aliceSession.token })
  assert.equal(fullStream.status, 200)
  const fullBytes = new Uint8Array(await fullStream.arrayBuffer())
  assert.equal(Buffer.from(fullBytes.slice(0, 4)).toString('ascii'), 'RIFF')

  const rangeStream = await api(port, demoTicket.streamUrl, { token: aliceSession.token, headers: { range: 'bytes=0-43' } })
  assert.equal(rangeStream.status, 206)
  assert.ok(rangeStream.headers.get('content-range')?.startsWith('bytes 0-43/'))
  assert.equal((await rangeStream.arrayBuffer()).byteLength, 44)
  console.log('SELF_HOSTED search=2 full=200 range=206')

  // 3. Personal upload private-by-default + cross-user ticket isolation (403)
  const sampleAudio = Buffer.from(fullBytes.slice(0, 128)).toString('base64')
  const uploadRes = (await (await api(port, '/api/catalog/personal/upload', {
    method: 'POST', token: aliceSession.token,
    body: { title: 'Alice Private Loop', artist: 'Alice', versionLabel: 'demo', durationMs: 2000, shared: false, filename: 'loop.wav', audioBase64: sampleAudio }
  })).json()).data
  const privRecId = uploadRes.recordingId
  const privSrcId = uploadRes.sourceId

  const bobSearchPriv = (await (await api(port, '/api/catalog/search?q=Alice+Private+Loop', { token: bobSession.token })).json()).data
  assert.equal(bobSearchPriv.searchableCount, 0)
  const bobDeniedReq = await api(port, '/api/catalog/recordings/' + privRecId + '/playback', { method: 'POST', token: bobSession.token, body: {} })
  assert.equal(bobDeniedReq.status, 403)

  const alicePrivTicket = (await (await api(port, '/api/catalog/recordings/' + privRecId + '/playback', {
    method: 'POST', token: aliceSession.token, body: {}
  })).json()).data
  assert.equal((await api(port, alicePrivTicket.streamUrl, { token: aliceSession.token })).status, 200)
  // Cross-user ticket theft must return 403!
  assert.equal((await api(port, alicePrivTicket.streamUrl, { token: bobSession.token })).status, 403)
  console.log('PERSONAL_ISOLATION bob_search=0 bob_ticket_stolen=403')

  // 4. Explicit sharing toggle & live revocation
  assert.equal((await api(port, '/api/catalog/personal/' + privSrcId + '/share', {
    method: 'POST', token: bobSession.token, body: { shared: true }
  })).status, 403)
  assert.equal((await api(port, '/api/catalog/personal/' + privSrcId + '/share', {
    method: 'POST', token: aliceSession.token, body: { shared: true }
  })).status, 200)
  const bobSharedTicket = (await (await api(port, '/api/catalog/recordings/' + privRecId + '/playback', {
    method: 'POST', token: bobSession.token, body: {}
  })).json()).data
  assert.equal((await api(port, bobSharedTicket.streamUrl, { token: bobSession.token })).status, 200)
  assert.equal((await api(port, '/api/catalog/personal/' + privSrcId + '/share', {
    method: 'POST', token: aliceSession.token, body: { shared: false }
  })).status, 200)
  assert.equal((await api(port, bobSharedTicket.streamUrl, { token: bobSession.token })).status, 403)
  console.log('PERSONAL_SHARE_TOGGLE share_ok=200 unshare_revoked=403')

  // 5. Room common playability summary without leaking private member ownership
  const created = (await (await api(port, '/api/room-operate', {
    method: 'POST',
    body: {
      operateType: 'CREATE', nickName: 'alice', roomName: 'cat-room',
      roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/cat.mp3' },
      'x-pt-local-id': aliceLegacy, 'x-pt-stamp': Date.now()
    }
  })).json()).data
  const roomId = created.roomId
  await api(port, '/api/room-operate', {
    method: 'POST', body: { operateType: 'ENTER', roomId, nickName: 'alice', 'x-pt-local-id': aliceLegacy, 'x-pt-stamp': Date.now() }
  })
  await api(port, '/api/room-operate', {
    method: 'POST', body: { operateType: 'ENTER', roomId, nickName: 'bob', 'x-pt-local-id': bobLegacy, 'x-pt-stamp': Date.now() }
  })

  const bobRoomPlayability = (await (await api(port, '/api/catalog/rooms/' + roomId + '/playability', {
    method: 'POST', token: bobSession.token,
    body: { recordingIds: ['rec-midnight-rain-studio', 'rec-skyline-echo', privRecId] }
  })).json()).data
  assert.equal(bobRoomPlayability.searchableCount, 3)
  assert.equal(bobRoomPlayability.myPlayableCount, 1)
  assert.equal(bobRoomPlayability.roomCommonPlayableCount, 1)
  const rawBobSummary = JSON.stringify(bobRoomPlayability)
  assert.ok(!rawBobSummary.includes(aliceSession.userId) && !rawBobSummary.includes(aliceLegacy))
  console.log('ROOM_PLAYABILITY common=1 my=1 privacy_leak=false')

  // 6. Logout revokes session and tickets
  assert.equal((await api(port, '/api/auth/logout', { method: 'POST', token: aliceSession.token })).status, 200)
  assert.equal((await api(port, alicePrivTicket.streamUrl, { token: aliceSession.token })).status, 401)
  assert.equal((await api(port, '/api/catalog/recordings/rec-midnight-rain-studio/playback', {
    method: 'POST', token: aliceSession.token, body: {}
  })).status, 401)
  console.log('LOGOUT_REVOKED session=401 stream=401')
  assert.equal(child.exitCode, null)
} catch (err) {
  console.error(output.slice(-25).join('\n'))
  throw err
} finally {
  child.kill()
  await exited
  await rm(dir, { recursive: true, force: true, maxRetries: 3 })
}
console.log('PASS 02a Java catalog & auth, process and temporary storage cleaned up')
