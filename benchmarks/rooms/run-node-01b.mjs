import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { verifyLifecycleCompat, verifyStaleConnections } from './contract-01b.mjs'

const host = '127.0.0.1'
const reservation = createServer().listen(0, host)
await once(reservation, 'listening')
const { port } = reservation.address()
reservation.close()
await once(reservation, 'close')

const dir = await mkdtemp(join(tmpdir(), 'listen-01b-node-'))
const db = join(dir, 'room.db')
const child = spawn(process.execPath, ['--import', 'tsx', 'src/index.ts'], {
  cwd: new URL('../../server/', import.meta.url),
  stdio: ['ignore', 'pipe', 'inherit'],
  env: {
    PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: dir, TEMP: dir, TMPDIR: dir,
    DOTENV_CONFIG_PATH: join(dir, 'empty.env'), HOST: host, PORT: String(port),
    DATABASE_PROVIDER: 'sqlite', SQLITE_DB_PATH: db, UPLOAD_DIR: join(dir, 'uploads'),
    NETEASE_OPENAPI_ENABLED: 'false', QQ_MUSIC_COOKIE_FILE: join(dir, 'no-cookie')
  }
})

const exited = once(child, 'close')
const lines = createInterface({ input: child.stdout })
try {
  const ready = new Promise((resolve, reject) => {
    const seen = new Set()
    lines.on('line', line => {
      seen.add(line)
      if (seen.has('podcast-together API listening on http://' + host + ':' + port)
        && seen.has('SQLite database: ' + db) && seen.has('NetEase OpenAPI: disabled')) resolve()
    })
    lines.on('close', () => reject(new Error('Server exited before startup')))
    AbortSignal.timeout(15000).onabort = () => reject(new Error('Server startup timed out'))
  })
  await ready
  const res = await fetch('http://' + host + ':' + port + '/health', {
    redirect: 'error', signal: AbortSignal.timeout(3000)
  })
  assert.equal(res.status, 200)
  assert.deepEqual((await res.json()).data, { status: 'ok', databaseProvider: 'sqlite' })
  console.log('Node', process.version, 'pid', child.pid, 'port', port, 'SQLite OK')
  await verifyLifecycleCompat(port)
  await verifyStaleConnections(port, { expectActiveClose: false })
  assert.equal(child.exitCode, null)
} finally {
  child.kill()
  await exited
  await rm(dir, { recursive: true, force: true, maxRetries: 3 })
}
console.log('PASS 01b Node, process and temporary database cleaned up')
