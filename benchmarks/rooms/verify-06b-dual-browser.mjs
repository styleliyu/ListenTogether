// Real two-browser React E2E playback verification for 06b:
// - Builds current React app into an isolated temp dir pointing at a live rooms.jar instance
// - Launches real Chromium with TWO isolated BrowserContexts (Alice=owner, Bob=member)
// - Verifies: pt-service/TIME 200, Agent point-song & playback on both browsers,
//   AI DJ refill & playback on both browsers, real progress-bar seek sync across browsers,
//   single-user auth loss pausing ONLY that user while the other keeps playing,
//   track switch + clicking "恢复跟听" to catch up, WS reconnect consistency, and zero secret leak in WS.
import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { access, cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { extname, join, normalize } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const ROOT = fileURLToPath(new URL('../..', import.meta.url))
const JAR = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
await access(JAR)

const CHROME_CANDIDATES = [
  join(process.env.LOCALAPPDATA || '', 'ms-playwright', 'chromium-1223', 'chrome-win64', 'chrome.exe'),
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
]

let chromePath = null
for (const c of CHROME_CANDIDATES) {
  try {
    await access(c)
    chromePath = c
    break
  } catch { /* try next */ }
}
assert.ok(chromePath, 'No Chromium/Chrome/Edge binary found')

function makeToneWav(seconds, freqHz = 330, sampleRate = 8000) {
  const numSamples = Math.floor(seconds * sampleRate)
  const dataSize = numSamples * 2
  const buf = Buffer.alloc(44 + dataSize)
  buf.write('RIFF', 0)
  buf.writeUInt32LE(36 + dataSize, 4)
  buf.write('WAVEfmt ', 8)
  buf.writeUInt32LE(16, 16)
  buf.writeUInt16LE(1, 20)
  buf.writeUInt16LE(1, 22)
  buf.writeUInt32LE(sampleRate, 24)
  buf.writeUInt32LE(sampleRate * 2, 28)
  buf.writeUInt16LE(2, 32)
  buf.writeUInt16LE(16, 34)
  buf.write('data', 36)
  buf.writeUInt32LE(dataSize, 40)
  for (let i = 0; i < numSamples; i++) {
    const sample = Math.round(Math.sin((2 * Math.PI * freqHz * i) / sampleRate) * 10000)
    buf.writeInt16LE(sample, 44 + i * 2)
  }
  return buf
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json',
  '.webmanifest': 'application/manifest+json',
  '.wav': 'audio/wav',
}

class CdpClient {
  constructor(wsUrl) {
    this.wsUrl = wsUrl
    this.nextId = 1
    this.pending = new Map()
    this.listeners = new Map()
  }
  async connect() {
    this.ws = new WebSocket(this.wsUrl)
    await new Promise((resolve, reject) => {
      this.ws.onopen = resolve
      this.ws.onerror = reject
    })
    this.ws.onmessage = ({ data }) => {
      const msg = JSON.parse(data)
      if (msg.id && this.pending.has(msg.id)) {
        const { resolve, reject } = this.pending.get(msg.id)
        this.pending.delete(msg.id)
        if (msg.error) reject(new Error(`CDP ${msg.error.code}: ${msg.error.message}`))
        else resolve(msg.result)
        return
      }
      if (msg.method) {
        const list = this.listeners.get(msg.method) || []
        for (const fn of list) fn(msg.params, msg.sessionId)
      }
    }
  }
  on(method, fn) {
    if (!this.listeners.has(method)) this.listeners.set(method, [])
    this.listeners.get(method).push(fn)
  }
  send(method, params = {}, sessionId = undefined) {
    const id = this.nextId++
    const payload = sessionId ? { id, method, params, sessionId } : { id, method, params }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id)
        reject(new Error(`CDP timeout: ${method}`))
      }, 20000)
      timer.unref()
      this.pending.set(id, {
        resolve: (v) => { clearTimeout(timer); resolve(v) },
        reject: (e) => { clearTimeout(timer); reject(e) },
      })
      this.ws.send(JSON.stringify(payload))
    })
  }
  close() {
    try { this.ws?.close() } catch { /* ignore */ }
  }
}

async function waitUntil(desc, fn, timeoutMs = 15000, intervalMs = 120) {
  const deadline = Date.now() + timeoutMs
  let lastErr
  while (Date.now() < deadline) {
    try {
      const val = await fn()
      if (val) return val
    } catch (e) {
      lastErr = e
    }
    await delay(intervalMs)
  }
  throw new Error(`Timeout waiting for ${desc}${lastErr ? `: ${lastErr.message}` : ''}`)
}

const workDir = await mkdtemp(join(tmpdir(), 'listen-06b-browser-'))
const javaDir = join(workDir, 'java')
const webBuildDir = join(workDir, 'web')
const chromeProfileDir = join(workDir, 'chrome-profile')
let javaProc = null
let chromeProc = null
let webServer = null
let cdp = null

try {
  // 1. Start real rooms.jar
  await cp(join(ROOT, 'package.json'), join(webBuildDir, 'package.json'))
  javaProc = spawn('java', [
    '-Djava.io.tmpdir=' + workDir, '-jar', JAR,
    '--server.address=127.0.0.1', '--server.port=0',
    '--app.dj.scheduler-enabled=false', '--app.agent.mode=local',
    '--app.catalog.storage-dir=' + join(javaDir, 'catalog'),
    '--spring.datasource.url=jdbc:h2:mem:dualbrowser;MODE=PostgreSQL;DB_CLOSE_DELAY=-1',
  ], {
    cwd: workDir, stdio: ['ignore', 'pipe', 'inherit'],
    env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: workDir, TEMP: workDir },
  })
  const javaExited = new Promise(resolve => javaProc.once('close', resolve))
  const javaLines = createInterface({ input: javaProc.stdout })
  const javaPort = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Java startup timeout')), 30000)
    timer.unref()
    javaProc.once('error', reject)
    javaLines.on('line', line => {
      const m = line.match(/Tomcat started on port (\d+) /)
      if (m) { clearTimeout(timer); resolve(Number(m[1])) }
    })
  })
  const apiOrigin = `http://127.0.0.1:${javaPort}`
  console.log('Java started on port', javaPort)

  // 2. Build React app in isolated temp directory pointing to live Java instance
  for (const f of ['pnpm-lock.yaml', 'tsconfig.json', 'tsconfig.node.json', 'vite.config.ts', 'index.html']) {
    await cp(join(ROOT, f), join(webBuildDir, f))
  }
  await cp(join(ROOT, 'src'), join(webBuildDir, 'src'), { recursive: true })
  try { await cp(join(ROOT, 'public'), join(webBuildDir, 'public'), { recursive: true }) } catch { /* optional */ }
  await writeFile(join(webBuildDir, '.env'), [
    `VITE_API_URL=${apiOrigin}/api`,
    `VITE_WEBSOCKET_URL=ws://127.0.0.1:${javaPort}/ws`,
    'VITE_HEARTBEAT_PERIOD=15',
  ].join('\n'))

  execFileSync('cmd.exe', ['/c', 'pnpm install --offline --frozen-lockfile --ignore-scripts && pnpm run build'], {
    cwd: webBuildDir, stdio: 'pipe', timeout: 180000,
  })
  const distDir = join(webBuildDir, 'dist')
  console.log('Isolated React build OK')

  // 3. Start local static server serving dist/ + real public test WAV
  const publicWav = makeToneWav(8, 262)
  webServer = createServer(async (req, res) => {
    try {
      const urlPath = new URL(req.url || '/', 'http://127.0.0.1').pathname
      if (urlPath === '/test-audio/public-init.wav') {
        res.writeHead(200, {
          'Content-Type': 'audio/wav',
          'Content-Length': publicWav.length,
          'Accept-Ranges': 'bytes',
          'Access-Control-Allow-Origin': '*',
        })
        res.end(publicWav)
        return
      }
      let rel = normalize(urlPath).replace(/^([/\\])+/, '')
      if (!rel || rel === '.') rel = 'index.html'
      let filePath = join(distDir, rel)
      let content
      try {
        content = await readFile(filePath)
      } catch {
        filePath = join(distDir, 'index.html')
        content = await readFile(filePath)
      }
      res.writeHead(200, { 'Content-Type': MIME[extname(filePath)] || 'application/octet-stream' })
      res.end(content)
    } catch (e) {
      res.writeHead(500)
      res.end(String(e))
    }
  })
  webServer.listen(0, '127.0.0.1')
  await once(webServer, 'listening')
  const webPort = webServer.address().port
  const webOrigin = `http://127.0.0.1:${webPort}`
  console.log('Static web server on', webOrigin)

  // 4. Create room + pre-seed Alice's identity & room via API
  const aliceNonce = 'alice-' + randomUUID()
  const bobNonce = 'bob-' + randomUUID()

  async function apiPost(path, body, token) {
    const headers = { 'content-type': 'application/json' }
    if (token) headers.authorization = 'Bearer ' + token
    const res = await fetch(`${apiOrigin}${path}`, { method: 'POST', headers, body: JSON.stringify(body) })
    const json = await res.json()
    return { status: res.status, json }
  }

  const aliceAuth = (await apiPost('/api/auth/session', { nickName: 'Alice', legacyLocalId: aliceNonce })).json.data
  const bobAuth = (await apiPost('/api/auth/session', { nickName: 'Bob', legacyLocalId: bobNonce })).json.data

  // Upload two real 8-second WAVs: one shared (for seek sync across both browsers), one private to Alice (for auth loss!)
  const sharedWavB64 = makeToneWav(8, 392).toString('base64')
  const privateWavB64 = makeToneWav(10, 440).toString('base64')
  const checkLiveRevoke = process.argv.includes('--live-revoke')
  const sharedUpload = (await apiPost('/api/catalog/personal/upload', {
    title: 'Shared 8s Studio', artist: 'Alice', versionLabel: 'studio', durationMs: 8000,
    shared: true, filename: 'shared-8s.wav', audioBase64: sharedWavB64,
  }, checkLiveRevoke ? bobAuth.token : aliceAuth.token)).json.data
  const privateUpload = (await apiPost('/api/catalog/personal/upload', {
    title: 'Alice Private 10s', artist: 'Alice', versionLabel: 'private', durationMs: 10000,
    shared: false, filename: 'private-10s.wav', audioBase64: privateWavB64,
  }, aliceAuth.token)).json.data

  const createRes = (await apiPost('/api/room-operate', {
    operateType: 'CREATE', nickName: 'Alice', roomName: '06b-dual-browser',
    roomData: {
      infoType: 'podcast', title: 'Public Init Track', audioUrl: `${webOrigin}/test-audio/public-init.wav`,
      queue: {
        items: [
          { id: 'pub-0', sourceType: 'audio', title: 'Public Init Track', artist: 'Host', audioUrl: `${webOrigin}/test-audio/public-init.wav` },
          { id: 'shared-1', recordingId: sharedUpload.recordingId, sourceType: 'personal', title: 'Shared 8s Studio', artist: 'Alice', audioUrl: '' },
          { id: 'priv-2', recordingId: privateUpload.recordingId, sourceType: 'personal', title: 'Alice Private 10s', artist: 'Alice', audioUrl: '' },
        ],
        currentIndex: 0, playMode: 'sequence',
      },
    },
    'x-pt-local-id': aliceNonce, 'x-pt-stamp': Date.now(),
  }, aliceAuth.token)).json
  assert.equal(createRes.code, '0000')
  const roomId = createRes.data.roomId
  console.log('Room created:', roomId)

  // 5. Launch headless Chromium with autoplay allowed
  chromeProc = spawn(chromePath, [
    '--headless=new', '--remote-debugging-port=0',
    '--autoplay-policy=no-user-gesture-required',
    '--no-sandbox', '--disable-gpu', '--disable-dev-shm-usage',
    '--user-data-dir=' + chromeProfileDir,
    'about:blank',
  ], { stdio: ['ignore', 'pipe', 'pipe'] })
  const chromeExited = new Promise(resolve => chromeProc.once('close', resolve))
  const chromeErr = createInterface({ input: chromeProc.stderr })
  const wsEndpoint = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Chrome DevTools startup timeout')), 20000)
    timer.unref()
    chromeProc.once('error', reject)
    chromeErr.on('line', line => {
      const m = line.match(/DevTools listening on (ws:\/\/\S+)/)
      if (m) { clearTimeout(timer); resolve(m[1]) }
    })
  })

  cdp = new CdpClient(wsEndpoint)
  await cdp.connect()

  // Track network & WS frames across both pages
  let timeSync200Seen = false
  const wsLeaks = []
  const pageErrors = []
  const consoleLogs = []
  cdp.on('Runtime.consoleAPICalled', (params) => {
    const text = (params.args || []).map(a => a.value ?? a.description ?? '').join(' ')
    consoleLogs.push(`[${params.type}] ${text}`)
  })

  cdp.on('Network.responseReceived', (params) => {
    if (params.response?.url?.includes('/api/pt-service') && params.response.status === 200) {
      timeSync200Seen = true
    }
  })
  cdp.on('Network.webSocketFrameSent', (params) => {
    const payload = params.response?.payloadData || ''
    if (payload.includes('/api/catalog/stream/') || payload.includes('blob:')) {
      wsLeaks.push('SENT:' + payload.slice(0, 120))
    }
  })
  cdp.on('Network.webSocketFrameReceived', (params) => {
    const payload = params.response?.payloadData || ''
    if (payload.includes('/api/catalog/stream/') || payload.includes('blob:')) {
      wsLeaks.push('RECV:' + payload.slice(0, 120))
    }
  })
  cdp.on('Runtime.exceptionThrown', (params) => {
    pageErrors.push(params.exceptionDetails?.text || 'runtime exception')
  })

  async function openBrowserPage(name, nonce, serverSession) {
    const { browserContextId } = await cdp.send('Target.createBrowserContext')
    const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank', browserContextId })
    const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true })
    await cdp.send('Page.enable', {}, sessionId)
    await cdp.send('Runtime.enable', {}, sessionId)
    await cdp.send('Network.enable', {}, sessionId)

    // Pre-seed user_data & server session on origin, and record real HTMLAudioElement created by Shikwasa
    await cdp.send('Page.addScriptToEvaluateOnNewDocument', {
      source: `
        window.__audios = [];
        const OrigAudio = window.Audio;
        window.Audio = function(...args) {
          const el = new OrigAudio(...args);
          window.__audios.push(el);
          return el;
        };
        window.Audio.prototype = OrigAudio.prototype;
        const origCreate = document.createElement.bind(document);
        document.createElement = function(tag, opts) {
          const el = origCreate(tag, opts);
          if (String(tag).toLowerCase() === 'audio') window.__audios.push(el);
          return el;
        };
        if (location.origin === ${JSON.stringify(webOrigin)}) {
          localStorage.setItem('pd_user_data', JSON.stringify({ data: { nickName: ${JSON.stringify(name)}, nonce: ${JSON.stringify(nonce)} }, stamp: Date.now() }));
          sessionStorage.setItem('acl_server_session_v1', JSON.stringify({
            token: ${JSON.stringify(serverSession.token)},
            userId: ${JSON.stringify(serverSession.userId)},
            legacyLocalId: ${JSON.stringify(nonce)},
            expiresAt: ${JSON.stringify(serverSession.expiresAt)}
          }));
        }
      `,
    }, sessionId)

    await cdp.send('Page.navigate', { url: `${webOrigin}/room/${roomId}` }, sessionId)

    const evalJs = async (expression) => {
      const r = await cdp.send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true }, sessionId)
      if (r.exceptionDetails) {
        throw new Error(`${name} eval error: ${r.exceptionDetails.exception?.description || r.exceptionDetails.text}`)
      }
      return r.result?.value
    }

    const audioState = () => evalJs(`(() => {
      const list = window.__audios || [];
      const a = [...list].reverse().find(el => el && (el.currentSrc || el.src)) || document.querySelector('audio') || list[list.length - 1] || null;
      const items = [...document.querySelectorAll('.queue-item .queue-title')].map(el => el.textContent?.trim());
      const activeTitle = document.querySelector('.queue-item_active .queue-title')?.textContent?.trim() || '';
      const banner = document.querySelector('[data-testid="following-paused-banner"]')?.textContent?.trim() || '';
      const hasShikwasa = Boolean(document.querySelector('.shk-player, .shk-bar_wrap'));
      return {
        url: location.href,
        exists: Boolean(a),
        hasShikwasa,
        audioCount: list.length,
        src: a?.currentSrc || a?.src || '',
        paused: a ? a.paused : true,
        ended: a ? a.ended : false,
        readyState: a ? a.readyState : 0,
        networkState: a ? a.networkState : 0,
        errorCode: a?.error?.code ?? null,
        duration: a && Number.isFinite(a.duration) ? Number(a.duration.toFixed(3)) : 0,
        currentTime: a ? Number(a.currentTime.toFixed(3)) : 0,
        queueCount: items.length,
        items,
        activeIndex: [...document.querySelectorAll('.queue-item')].findIndex(el => el.classList.contains('queue-item_active')),
        activeTitle,
        banner,
      };
    })()`)

    return { name, browserContextId, targetId, sessionId, evalJs, audioState }
  }

  const alice = await openBrowserPage('Alice', aliceNonce, aliceAuth)
  const bob = await openBrowserPage('Bob', bobNonce, bobAuth)

  // Wait until both browsers entered the room and rendered queue (3 items)
  try {
    await waitUntil('both browsers entered room', async () => {
      const a = await alice.audioState()
      const b = await bob.audioState()
      return a.queueCount === 3 && b.queueCount === 3 && a.exists && b.exists && a.hasShikwasa && b.hasShikwasa
    })
  } catch (e) {
    console.error('DIAGNOSTIC Alice:', await alice.audioState())
    console.error('DIAGNOSTIC Bob:', await bob.audioState())
    console.error('DIAGNOSTIC pageErrors:', pageErrors)
    throw e
  }
  await waitUntil('pt-service/TIME 200', async () => timeSync200Seen, 8000)
  console.log('CHECK 1 PASS: Both browsers entered room, pt-service/TIME=200')

  // Scenario A: Real Agent UI point-song -> Confirm -> Play on BOTH browsers
  await alice.evalJs(`(() => {
    const tab = [...document.querySelectorAll('button[role="tab"]')].find(b => b.textContent?.includes('AI 助手'));
    tab?.click();
    return Boolean(tab);
  })()`)
  await alice.evalJs(`(() => {
    const ta = document.querySelector('#room-chat-message');
    const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
    setter.call(ta, '来1首夜间写代码的纯音乐');
    ta.dispatchEvent(new Event('input', { bubbles: true }));
  })()`)
  await alice.evalJs(`document.querySelector('.room-chat__form button[type="submit"]')?.click()`)
  await waitUntil('Agent preview card rendered', () => alice.evalJs(`Boolean(document.querySelector('.room-agent__card'))`))
  await alice.evalJs(`(() => {
    const btn = [...document.querySelectorAll('.room-agent__actions button')].find(b => b.textContent?.includes('确认执行'));
    btn?.click();
    return Boolean(btn);
  })()`)

  await waitUntil('Agent song appears in BOTH queues (4 items)', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    return a.queueCount === 4 && b.queueCount === 4
  })

  // Switch to Agent song (index 3) and verify BOTH browsers load blob: stream and advance currentTime!
  await alice.evalJs(`document.querySelectorAll('.queue-item__main')[3]?.click()`)
  const agentStart = await waitUntil('Agent song playing on BOTH browsers', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    if (a.activeIndex === 3 && b.activeIndex === 3 && a.activeTitle === b.activeTitle
      && a.src.startsWith('blob:') && b.src.startsWith('blob:')
      && a.duration >= 1.5 && b.duration >= 1.5
      && !a.paused && !b.paused) {
      return { a, b }
    }
    return null
  })
  const agentAfter = await waitUntil('Agent currentTime advances >= 0.3s on BOTH browsers', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    if (a.src === agentStart.a.src && b.src === agentStart.b.src
      && a.currentTime >= agentStart.a.currentTime + 0.3 && b.currentTime >= agentStart.b.currentTime + 0.3) {
      return { a, b }
    }
    return null
  }, 5000, 100)
  console.log('CHECK 2 PASS: Agent track playing via personal blob: stream on BOTH browsers',
    { alice: `${agentStart.a.currentTime}s->${agentAfter.a.currentTime}s (dur=${agentAfter.a.duration}s)`,
      bob: `${agentStart.b.currentTime}s->${agentAfter.b.currentTime}s (dur=${agentAfter.b.duration}s)` })

  // Scenario B: Real AI DJ button click -> Refill -> Play on BOTH browsers
  await alice.evalJs(`(() => {
    const btn = [...document.querySelectorAll('.room-dj__btn')].find(b => b.textContent?.includes('开启 AI DJ'));
    btn?.click();
    return Boolean(btn);
  })()`)
  await waitUntil('DJ song appears in BOTH queues (5 items)', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    return a.queueCount === 5 && b.queueCount === 5
  })
  await alice.evalJs(`document.querySelectorAll('.queue-item__main')[4]?.click()`)
  const djStart = await waitUntil('DJ song playing on BOTH browsers', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    if (a.activeIndex === 4 && b.activeIndex === 4 && a.activeTitle === b.activeTitle
      && a.src !== agentAfter.a.src && b.src !== agentAfter.b.src
      && a.src.startsWith('blob:') && b.src.startsWith('blob:')
      && a.duration >= 1.5 && b.duration >= 1.5
      && !a.paused && !b.paused) {
      return { a, b }
    }
    return null
  })
  const djAfter = await waitUntil('DJ currentTime advances >= 0.3s on BOTH browsers', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    if (a.src === djStart.a.src && b.src === djStart.b.src
      && a.currentTime >= djStart.a.currentTime + 0.3 && b.currentTime >= djStart.b.currentTime + 0.3) {
      return { a, b }
    }
    return null
  }, 5000, 100)
  console.log('CHECK 3 PASS: AI DJ track playing via personal blob: stream on BOTH browsers',
    { alice: `${djStart.a.currentTime}s->${djAfter.a.currentTime}s (dur=${djAfter.a.duration}s)`,
      bob: `${djStart.b.currentTime}s->${djAfter.b.currentTime}s (dur=${djAfter.b.duration}s)` })

  // Scenario C: Real Seek Sync on controlled 8s track (index 1: Shared 8s Studio)
  await alice.evalJs(`document.querySelectorAll('.queue-item__main')[1]?.click()`)
  await waitUntil('Shared 8s track playing on BOTH browsers', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    return a.activeTitle === 'Shared 8s Studio' && b.activeTitle === 'Shared 8s Studio'
      && a.src.startsWith('blob:') && b.src.startsWith('blob:')
      && a.duration >= 7.5 && b.duration >= 7.5
      && !a.paused && !b.paused
  })
  // Wait for initial STALE_PLAYBACK_REPORT_SUPPRESS_MS (2.5s) to expire before user seeks!
  await delay(2700)
  const beforeSeek = await bob.audioState()
  const seekStarted = performance.now()
  // Trigger real pointer seek on Shikwasa progress bar at 68% (~5.4s)
  await alice.evalJs(`(() => {
    const bar = document.querySelector('.shk-bar_wrap');
    const rect = bar.getBoundingClientRect();
    const x = rect.left + rect.width * 0.68;
    const y = rect.top + rect.height / 2;
    bar.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, button: 0, clientX: x, clientY: y }));
    window.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, button: 0, clientX: x, clientY: y }));
  })()`)
  const syncedSeek = await waitUntil('Bob synced to Alice seek >= 4.5s', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    const naturalPosition = beforeSeek.currentTime + (performance.now() - seekStarted) / 1000
    if (b.src === beforeSeek.src && b.currentTime > naturalPosition + 1
      && a.currentTime >= 4.5 && b.currentTime >= 4.5 && Math.abs(a.currentTime - b.currentTime) < 1) return { a, b }
    return null
  }, 8000)
  console.log('CHECK 4 PASS: Seek synchronized across both browsers',
    { aliceSec: syncedSeek.a.currentTime, bobSec: syncedSeek.b.currentTime })

  // Scenario D: Single-user auth loss -> pauses ONLY Bob -> Alice keeps playing -> switch track -> Bob clicks 恢复跟听
  await alice.evalJs(`document.querySelectorAll('.queue-item__main')[2]?.click()`)
  await waitUntil('Alice playing private 10s track while Bob shows auth-loss banner', async () => {
    const a = await alice.audioState()
    const b = await bob.audioState()
    return a.activeTitle === 'Alice Private 10s'
      && a.src.startsWith('blob:') && a.duration >= 9.5 && !a.paused
      && b.banner.length > 0 && b.paused
  })
  const aliceBeforePauseCheck = await alice.audioState()
  await delay(1000)
  const aliceDuringBobAuthLoss = await alice.audioState()
  const bobStillPaused = await bob.audioState()
  assert.ok(!aliceDuringBobAuthLoss.paused && aliceDuringBobAuthLoss.currentTime > aliceBeforePauseCheck.currentTime + 0.5,
    'Alice playback was disturbed by Bob auth loss!')
  assert.ok(bobStillPaused.banner.length > 0 && bobStillPaused.paused, 'Bob should stay paused during auth loss')
  console.log('CHECK 5 PASS: Bob auth loss paused ONLY Bob; Alice played undisturbed',
    { aliceSec: `${aliceBeforePauseCheck.currentTime}s->${aliceDuringBobAuthLoss.currentTime}s`, bobBanner: bobStillPaused.banner })

  // Alice switches back to Shared 8s Studio -> Bob stays paused until clicking "恢复跟听"
  await alice.evalJs(`document.querySelectorAll('.queue-item__main')[1]?.click()`)
  await waitUntil('Alice playing Shared 8s Studio again', async () => {
    const a = await alice.audioState()
    return a.activeTitle === 'Shared 8s Studio' && a.src.startsWith('blob:') && a.duration === 8 && !a.paused
  })
  // Leave enough playback time for the live unshare scenario. Otherwise force a real catch-up seek.
  await delay(checkLiveRevoke ? 400 : 2400)
  const bobBeforeResume = await bob.audioState()
  assert.ok(bobBeforeResume.banner.length > 0 && bobBeforeResume.paused, 'Bob should remain paused before clicking Resume')

  // Bob clicks real "恢复跟听" button in React UI!
  await bob.evalJs(`document.querySelector('[data-testid="resume-following-btn"]')?.click()`)
  const bobResumed = await waitUntil('Bob resumed following & playing Shared 8s Studio', async () => {
    const b = await bob.audioState()
    if (!b.banner && b.activeTitle === 'Shared 8s Studio' && b.src.startsWith('blob:') && !b.paused && b.duration >= 7.5) {
      return b
    }
    return null
  })
  await delay(500)
  const bobResumedLater = await bob.audioState()
  const aliceAtResume = await alice.audioState()
  assert.equal(aliceAtResume.activeTitle, bobResumedLater.activeTitle)
  assert.ok(Math.abs(aliceAtResume.currentTime - bobResumedLater.currentTime) < 1.1, 'Resume did not align with Alice')
  assert.ok(bobResumedLater.currentTime > bobResumed.currentTime, 'Bob currentTime did not advance after resuming')
  console.log('CHECK 6 PASS: Bob recovered via 恢复跟听 button and caught up to new track',
    { aliceSec: aliceAtResume.currentTime, bobSec: `${bobResumed.currentTime}s->${bobResumedLater.currentTime}s` })

  // Scenario E: Reconnect consistency (reload Bob while Alice is in room -> Bob reconnects cleanly)
  await bob.evalJs('window.__beforeReload = true')
  await cdp.send('Page.reload', { ignoreCache: false }, bob.sessionId)
  const reloaded = await waitUntil('Bob reconnected with full 5-item queue & playable audio', async () => {
    if (await bob.evalJs('Boolean(window.__beforeReload)')) return false
    const b = await bob.audioState()
    if (b.queueCount === 5 && b.activeTitle === 'Shared 8s Studio' && b.src.startsWith('blob:')
      && b.src !== bobResumedLater.src && b.duration === 8 && !b.paused) return b
  })
  await delay(350)
  const [aReload, bReload] = await Promise.all([alice.audioState(), bob.audioState()])
  assert.deepEqual(bReload.items, aReload.items)
  assert.equal(bReload.src, reloaded.src)
  assert.ok(bReload.currentTime > reloaded.currentTime && aReload.activeIndex === 1 && bReload.activeIndex === 1)
  assert.ok(Math.abs(aReload.currentTime - bReload.currentTime) < 1.1, 'Reload did not align with Alice')
  console.log('CHECK 7 PASS: Reconnect restored consistent queue snapshot and personal playback',
    { aliceSec: aReload.currentTime, bobSec: bReload.currentTime })

  if (checkLiveRevoke) {
    const playing = await waitUntil('both playing before unshare', async () => {
      const a = await alice.audioState()
      const b = await bob.audioState()
      if (!a.paused && !b.paused && a.activeTitle === 'Shared 8s Studio'
        && b.activeTitle === a.activeTitle && a.currentTime < 3 && b.currentTime < 3) return { a, b }
    })
    const revoked = await apiPost('/api/catalog/personal/' + sharedUpload.sourceId + '/share',
      { shared: false }, bobAuth.token)
    assert.equal(revoked.status, 200)
    const denied = await apiPost('/api/catalog/recordings/' + sharedUpload.recordingId + '/playback',
      {}, aliceAuth.token)
    assert.equal(denied.status, 403)
    await delay(3500)
    const a = await alice.audioState()
    const b = await bob.audioState()
    console.log('LIVE_REVOKE', JSON.stringify({
      ticketStatus: denied.status, ownerTime: [playing.a.currentTime, a.currentTime],
      ownerPaused: a.paused, ownerBanner: Boolean(a.banner), uploaderTime: [playing.b.currentTime, b.currentTime],
      uploaderPaused: b.paused, sameTrack: a.activeTitle === playing.a.activeTitle && b.activeTitle === playing.b.activeTitle,
    }))
    assert.ok(!b.paused && b.currentTime > playing.b.currentTime + 1, 'uploader playback interrupted')
    assert.ok(a.paused && a.banner, 'owner still following after live unshare')
  }

  if (process.argv.includes('--empty-refill')) {
    // Remove the current shared recording last, then add a public link using the normal UI.
    for (const [step, index] of [4, 3, 2, 0, 0].entries()) {
      await alice.evalJs(`document.querySelectorAll('.queue-item__mini_danger')[${index}].click()`)
      await waitUntil('queue length ' + (4 - step), async () =>
        (await alice.audioState()).queueCount === 4 - step && (await bob.audioState()).queueCount === 4 - step)
      await delay(400)
    }
    const direct = webOrigin + '/test-audio/public-init.wav'
    await alice.evalJs(`(() => {
      const prompt = window.prompt
      window.prompt = () => ${JSON.stringify(direct)}
      try { document.querySelector('.queue-actions button').click() }
      finally { window.prompt = prompt }
    })()`)
    await waitUntil('public track selected on both clients', async () => {
      const states = await Promise.all([alice.audioState(), bob.audioState()])
      return states.every(s => s.queueCount === 1 && s.activeTitle === 'public-init.wav')
    })
    await bob.evalJs('window.__beforeReload = true')
    await cdp.send('Page.reload', {}, bob.sessionId)
    const players = await waitUntil('mounted audio after empty queue and Bob reconnect', async () => {
      if (await bob.evalJs('Boolean(window.__beforeReload)')) return false
      const states = await Promise.all([alice.audioState(), bob.audioState()])
      if (states.every(s => s.activeTitle === 'public-init.wav' && s.src && s.readyState >= 2)) return states
    })
    const removedHash = createHash('sha256').update(Buffer.from(sharedWavB64, 'base64')).digest('hex')
    const publicHash = createHash('sha256').update(publicWav).digest('hex')
    const sources = await Promise.all(players.map(async (state, i) => {
      const hash = await [alice, bob][i].evalJs(`(async () => {
        const srcUrl = ${JSON.stringify(state.src)}
        // Match <audio>'s Range header on HTTP URLs so host download-manager WFP hooks (e.g. IDM 204 on plain GET *.wav) do not hijack the probe fetch.
        const init = /^https?:/i.test(srcUrl) ? { headers: { Range: 'bytes=0-' }, cache: 'no-store' } : undefined
        const resp = await fetch(srcUrl, init)
        if (resp.status !== 200 && resp.status !== 206) throw new Error('Unexpected fetch status ' + resp.status + ' for ' + srcUrl)
        const body = await resp.arrayBuffer()
        const bytes = new Uint8Array(await crypto.subtle.digest('SHA-256', body))
        return Array.from(bytes, v => v.toString(16).padStart(2, '0')).join('')
      })()`)
      return { title: state.activeTitle, source: hash === publicHash ? 'public' : hash === removedHash ? 'removed' : 'unknown' }
    }))
    console.log('EMPTY_REFILL', JSON.stringify(sources))
    assert.ok(sources.every(s => s.source === 'public'), 'loaded audio does not match the new public item')
  }

  assert.deepEqual(wsLeaks, [], 'Personal stream URL or blob leaked into WS traffic: ' + wsLeaks.join(', '))
  assert.deepEqual(pageErrors, [], 'Uncaught page runtime exceptions: ' + pageErrors.join('; '))
  console.log('PASS 06b dual-browser real React playback & sync verification (all 7 checks green, zero WS leaks)')
} finally {
  cdp?.close()
  if (chromeProc) {
    chromeProc.kill()
    await delay(300)
  }
  if (webServer) webServer.close()
  if (javaProc) {
    javaProc.kill()
    await delay(300)
  }
  await rm(workDir, { recursive: true, force: true, maxRetries: 5 }).catch(() => undefined)
}
