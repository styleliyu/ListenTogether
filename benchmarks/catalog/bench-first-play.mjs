// 5-round alternating first-play P95 latency benchmark in real headless Chromium:
// Compares direct public WAV link playback vs self-hosted controlled personal ticketed stream playback
// (POST /api/catalog/recordings/{id}/playback -> GET /api/catalog/stream/{ticket} -> blob -> HTMLAudioElement playing).
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const JAR = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
await access(JAR)

const CHROME_CANDIDATES = [
  join(process.env.LOCALAPPDATA || '', 'ms-playwright', 'chromium-1223', 'chrome-win64', 'chrome.exe'),
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
]
let chromePath = null
for (const c of CHROME_CANDIDATES) {
  try { await access(c); chromePath = c; break } catch { /* next */ }
}
assert.ok(chromePath, 'No Chromium/Chrome/Edge binary found')

function pct(values, p) {
  const s = [...values].sort((a, b) => a - b)
  return Number(s[Math.min(s.length - 1, Math.ceil((p / 100) * s.length) - 1)].toFixed(2))
}
function median(values) {
  const s = [...values].sort((a, b) => a - b)
  const mid = Math.floor(s.length / 2)
  return Number((s.length % 2 ? s[mid] : (s[mid - 1] + s[mid]) / 2).toFixed(2))
}

function makeToneWav(seconds, freqHz = 220, sampleRate = 8000) {
  const dataSize = sampleRate * seconds
  const buf = Buffer.alloc(44 + dataSize)
  buf.write('RIFF', 0)
  buf.writeUInt32LE(36 + dataSize, 4)
  buf.write('WAVEfmt ', 8)
  buf.writeUInt32LE(16, 16)
  buf.writeUInt16LE(1, 20)
  buf.writeUInt16LE(1, 22)
  buf.writeUInt32LE(sampleRate, 24)
  buf.writeUInt32LE(sampleRate, 28)
  buf.writeUInt16LE(1, 32)
  buf.writeUInt16LE(8, 34)
  buf.write('data', 36)
  buf.writeUInt32LE(dataSize, 40)
  for (let i = 0; i < dataSize; i++) {
    buf.writeUInt8(128 + Math.round(18 * Math.sin(2 * Math.PI * freqHz * i / sampleRate)), 44 + i)
  }
  return buf
}

class Cdp {
  constructor(wsUrl) { this.wsUrl = wsUrl; this.id = 1; this.pending = new Map() }
  async connect() {
    this.ws = new WebSocket(this.wsUrl)
    await new Promise((res, rej) => { this.ws.onopen = res; this.ws.onerror = rej })
    this.ws.onmessage = ({ data }) => {
      const m = JSON.parse(data)
      if (m.id && this.pending.has(m.id)) {
        const { res, rej } = this.pending.get(m.id); this.pending.delete(m.id)
        if (m.error) rej(new Error(m.error.message)); else res(m.result)
      }
    }
  }
  send(method, params = {}, sessionId = undefined) {
    const id = this.id++
    return new Promise((res, rej) => {
      this.pending.set(id, { res, rej })
      this.ws.send(JSON.stringify(sessionId ? { id, method, params, sessionId } : { id, method, params }))
    })
  }
  close() { try { this.ws?.close() } catch { /* ignore */ } }
}

const workDir = await mkdtemp(join(tmpdir(), 'listen-first-play-'))
let javaProc = null
let chromeProc = null
let webServer = null
let cdp = null

try {
  javaProc = spawn('java', [
    '-Djava.io.tmpdir=' + workDir, '-jar', JAR,
    '--server.address=127.0.0.1', '--server.port=0',
    '--app.dj.scheduler-enabled=false', '--app.agent.mode=local',
    '--app.catalog.storage-dir=' + join(workDir, 'catalog'),
    '--spring.datasource.url=jdbc:h2:mem:firstplay;MODE=PostgreSQL;DB_CLOSE_DELAY=-1',
  ], {
    cwd: workDir, stdio: ['ignore', 'pipe', 'inherit'],
    env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: workDir, TEMP: workDir },
  })
  const javaLines = createInterface({ input: javaProc.stdout })
  const javaPort = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Java startup timeout')), 30000)
    timer.unref()
    javaLines.on('line', line => {
      const m = line.match(/Tomcat started on port (\d+) /)
      if (m) { clearTimeout(timer); resolve(Number(m[1])) }
    })
  })
  const apiOrigin = `http://127.0.0.1:${javaPort}`

  // Same-origin HTTP server (matching production Nginx): serves direct WAV and proxies /api/* to Java
  const directWav = makeToneWav(2, 220)
  webServer = createServer(async (req, res) => {
    const reqUrl = new URL(req.url || '/', 'http://127.0.0.1')
    const p = reqUrl.pathname
    if (p.startsWith('/api/')) {
      try {
        const chunks = []
        for await (const c of req) chunks.push(c)
        const headers = {}
        if (req.headers.authorization) headers.authorization = req.headers.authorization
        if (req.headers['content-type']) headers['content-type'] = req.headers['content-type']
        if (req.headers.range) headers.range = req.headers.range
        const upstream = await fetch(`${apiOrigin}${p}${reqUrl.search}`, {
          method: req.method,
          headers,
          body: ['GET', 'HEAD'].includes(req.method) ? undefined : Buffer.concat(chunks),
        })
        const outHeaders = {}
        upstream.headers.forEach((v, k) => { if (k !== 'transfer-encoding') outHeaders[k] = v })
        const body = Buffer.from(await upstream.arrayBuffer())
        res.writeHead(upstream.status, outHeaders)
        res.end(body)
      } catch (e) {
        res.writeHead(502)
        res.end(String(e))
      }
      return
    }
    if (p.startsWith('/direct/')) {
      res.writeHead(200, {
        'Content-Type': 'audio/wav',
        'Content-Length': directWav.length,
        'Cache-Control': 'no-store',
        'Access-Control-Allow-Origin': '*',
      })
      res.end(directWav)
      return
    }
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    res.end('<!doctype html><html><body><h1>first-play bench</h1></body></html>')
  })
  webServer.listen(0, '127.0.0.1')
  await once(webServer, 'listening')
  const webOrigin = `http://127.0.0.1:${webServer.address().port}`

  const sessionRes = await fetch(`${apiOrigin}/api/auth/session`, {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ nickName: 'bench', legacyLocalId: randomUUID() }),
  })
  const token = (await sessionRes.json()).data.token

  chromeProc = spawn(chromePath, [
    '--headless=new', '--remote-debugging-port=0',
    '--autoplay-policy=no-user-gesture-required',
    '--no-sandbox', '--disable-gpu', '--disable-dev-shm-usage',
    '--user-data-dir=' + join(workDir, 'chrome'),
    'about:blank',
  ], { stdio: ['ignore', 'pipe', 'pipe'] })
  const chromeErr = createInterface({ input: chromeProc.stderr })
  const wsEndpoint = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Chrome startup timeout')), 20000)
    timer.unref()
    chromeErr.on('line', line => {
      const m = line.match(/DevTools listening on (ws:\/\/\S+)/)
      if (m) { clearTimeout(timer); resolve(m[1]) }
    })
  })

  cdp = new Cdp(wsEndpoint)
  await cdp.connect()
  const { targetId } = await cdp.send('Target.createTarget', { url: webOrigin })
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true })
  await cdp.send('Runtime.enable', {}, sessionId)
  await delay(500)

  const evalJs = async (expression) => {
    const r = await cdp.send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true }, sessionId)
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text)
    return r.result?.value
  }

  const RECS = ['rec-midnight-rain-studio', 'rec-midnight-rain-live', 'rec-quiet-harbor', 'rec-neon-terminal', 'rec-ivory-nocturne']
  const ROUNDS = 5
  const SAMPLES_PER_ROUND = 12

  // Warmup BOTH direct and controlled pipelines (JVM JIT + Hikari + Chromium audio decoder)
  await evalJs(`(async () => {
    const token = ${JSON.stringify(token)};
    for (let i = 0; i < 4; i++) {
      const a1 = new Audio('/direct/warm.wav?i=' + i);
      await new Promise((res, rej) => { a1.oncanplay = res; a1.onerror = rej; });
      const tr = await fetch('/api/catalog/recordings/rec-midnight-rain-studio/playback', {
        method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token }, body: '{}', cache: 'no-store'
      });
      const tj = await tr.json();
      const sr = await fetch(tj.data.streamUrl, { headers: { Authorization: 'Bearer ' + token }, cache: 'no-store' });
      const url = URL.createObjectURL(await sr.blob());
      const a2 = new Audio(url);
      await new Promise((res, rej) => { a2.oncanplay = res; a2.onerror = rej; });
      URL.revokeObjectURL(url);
    }
  })()`)

  const directP95s = []
  const controlledP95s = []
  const rawRounds = []
  let failures = 0

  for (let round = 1; round <= ROUNDS; round++) {
    const order = round % 2 === 1 ? ['direct', 'controlled'] : ['controlled', 'direct']
    const roundRes = { round, order: order.join('_THEN_'), modes: {} }
    for (const mode of order) {
      const latencies = await evalJs(`(async () => {
        const recs = ${JSON.stringify(RECS)};
        const apiOrigin = ${JSON.stringify(apiOrigin)};
        const webOrigin = ${JSON.stringify(webOrigin)};
        const token = ${JSON.stringify(token)};
        const samples = [];
        for (let i = 0; i < ${SAMPLES_PER_ROUND}; i++) {
          const recId = recs[i % recs.length];
          const t0 = performance.now();
          let src;
          let revoke = () => {};
          if (${JSON.stringify(mode)} === 'direct') {
            src = '/direct/' + recId + '.wav?r=' + ${round} + '&i=' + i;
          } else {
            const tr = await fetch('/api/catalog/recordings/' + recId + '/playback', {
              method: 'POST',
              headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token },
              body: '{}',
              cache: 'no-store',
            });
            if (!tr.ok) throw new Error('ticket status ' + tr.status);
            const tj = await tr.json();
            const sr = await fetch(tj.data.streamUrl, {
              headers: { Authorization: 'Bearer ' + token },
              cache: 'no-store',
            });
            if (!sr.ok) throw new Error('stream status ' + sr.status);
            const blob = await sr.blob();
            src = URL.createObjectURL(blob);
            revoke = () => URL.revokeObjectURL(src);
          }
          const a = new Audio(src);
          await new Promise((res, rej) => {
            const timer = setTimeout(() => rej(new Error('audio play timeout')), 5000);
            a.addEventListener('canplay', () => { clearTimeout(timer); res(); }, { once: true });
            a.addEventListener('error', () => { clearTimeout(timer); rej(new Error('audio error')); }, { once: true });
          });
          await a.play();
          const elapsed = performance.now() - t0;
          a.pause();
          a.src = '';
          revoke();
          samples.push(Number(elapsed.toFixed(2)));
        }
        return samples;
      })()`)
      const p50 = pct(latencies, 50)
      const p95 = pct(latencies, 95)
      roundRes.modes[mode] = { samples: latencies.length, p50, p95, max: Math.max(...latencies) }
      if (mode === 'direct') directP95s.push(p95)
      else controlledP95s.push(p95)
    }
    rawRounds.push(roundRes)
  }

  const directMedianP95 = median(directP95s)
  const controlledMedianP95 = median(controlledP95s)
  const ratio = Number((controlledMedianP95 / Math.max(0.01, directMedianP95)).toFixed(3))
  const report = {
    rounds: ROUNDS,
    samplesPerModePerRound: SAMPLES_PER_ROUND,
    failures,
    directP95Ms: { values: directP95s, median: directMedianP95 },
    controlledSelfHostedP95Ms: { values: controlledP95s, median: controlledMedianP95 },
    p95Ratio: ratio,
    thresholdRatioMax: 1.2,
    rawRounds,
  }
  console.log('FIRST_PLAY_BENCH', JSON.stringify(report))
  assert.equal(failures, 0)
  assert.ok(ratio <= 1.2, `Controlled first-play P95 ratio ${ratio} exceeded 1.20x (${controlledMedianP95}ms vs ${directMedianP95}ms)`)
  console.log('PASS first-play 5-round alternating P95 benchmark')
} finally {
  cdp?.close()
  if (chromeProc) { chromeProc.kill(); await delay(200) }
  if (webServer) webServer.close()
  if (javaProc) { javaProc.kill(); await delay(200) }
  await rm(workDir, { recursive: true, force: true, maxRetries: 5 }).catch(() => undefined)
}
