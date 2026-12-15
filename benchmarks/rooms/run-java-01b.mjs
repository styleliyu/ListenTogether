import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'
import { verifyLifecycleCompat, verifyStaleConnections } from './contract-01b.mjs'

const jar = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))
await access(jar)
const dir = await mkdtemp(join(tmpdir(), 'listen-01b-java-'))
const child = spawn('java', [
  '-Djava.io.tmpdir=' + dir, '-jar', jar, '--server.port=0', '--server.address=127.0.0.1',
  '--spring.datasource.url=jdbc:h2:mem:contract01b;MODE=PostgreSQL;DB_CLOSE_DELAY=-1'
], {
  cwd: dir, stdio: ['ignore', 'pipe', 'inherit'],
  env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: dir, TEMP: dir }
})

const exited = new Promise(resolve => child.once('close', resolve))
const lines = createInterface({ input: child.stdout })
const output = []
try {
  const port = await new Promise((resolve, reject) => {
    child.once('error', reject)
    lines.on('close', () => reject(new Error('Java process exited before startup')))
    const timer = setTimeout(() => reject(new Error('Java startup timed out')), 30000)
    timer.unref()
    lines.on('line', line => {
      output.push(line)
      const match = line.match(/Tomcat started on port (\d+) /)
      if (match) {
        clearTimeout(timer)
        resolve(Number(match[1]))
      }
    })
  })
  assert.ok(output.some(line => line.includes('with PID ' + child.pid + ' ')), 'JVM identity mismatch')
  const health = await fetch('http://127.0.0.1:' + port + '/health', {
    redirect: 'error', signal: AbortSignal.timeout(3000)
  })
  assert.equal(health.status, 200)
  assert.equal((await health.json()).data.status, 'ok')
  assert.ok(output.some(line => line.includes('jdbc:h2:mem:contract01b')), 'Expected an isolated H2 database')
  console.log('Java pid', child.pid, 'port', port, 'H2 OK')
  await verifyLifecycleCompat(port)
  await verifyStaleConnections(port, { expectActiveClose: true })
  assert.equal(child.exitCode, null)
} catch (err) {
  console.error(output.slice(-25).join('\n'))
  throw err
} finally {
  child.kill()
  await exited
  await rm(dir, { recursive: true, force: true, maxRetries: 3 })
}
console.log('PASS 01b Java, process and temporary database cleaned up')
