param([Parameter(Mandatory)][string]$SourceRoot)
$ErrorActionPreference = 'Stop'
$src = (Resolve-Path -LiteralPath $SourceRoot).Path
$fixture = Join-Path $PSScriptRoot '../verify-06b-dual-browser.mjs'
$dir = [IO.Directory]::CreateTempSubdirectory('acl-06c-browser-').FullName
Write-Output "Isolated browser fixture: $dir"
New-Item -ItemType Directory "$dir/backend","$dir/benchmarks/rooms" | Out-Null
Copy-Item -Path "$src/backend/src","$src/backend/.mvn","$src/backend/mvnw.cmd","$src/backend/pom.xml" -Destination "$dir/backend" -Recurse
Copy-Item -Path "$src/src","$src/public","$src/index.html","$src/tsconfig*.json","$src/vite.config.ts","$src/package.json","$src/pnpm-lock.yaml" -Destination $dir -Recurse
Copy-Item -LiteralPath $fixture -Destination "$dir/benchmarks/rooms"
$oldJava = $env:JAVA_HOME
Push-Location $dir
try {
    $env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
    # Freeze the first Bob connection at the write boundary. The sender determines the timeout and close code.
$sender='backend/src/main/java/com/allcanlisten/room/RoomSessionSender.java'
$line='box.session.sendMessage(frame.message);'
$hook=@'
if ("slow=1".equals(box.session.getUri().getQuery())
                            && frame.message.getPayload().contains("\"currentIndex\":2")) {
                        new java.util.concurrent.CountDownLatch(1).await();
                    }
                    box.session.sendMessage(frame.message);
'@
$content=Get-Content $sender -Raw
if(-not $content.Contains($line)){throw 'no send point'}
$content.Replace($line,$hook) | Set-Content $sender
Push-Location backend
try {
    .\mvnw.cmd -o -B -ntp -DskipTests package *> ../jar.log
    if ($LASTEXITCODE -ne 0) { throw "See $dir/jar.log" }
} finally { Pop-Location }
$source=Get-Content benchmarks/rooms/verify-06b-dual-browser.mjs -Raw
$instrument=@'
        window.__trace = {opened:0, closed:[], indexes:[], sent:[], heartbeat:[], rejected:[]}
        const trace = window.__trace
        window.addEventListener('unhandledrejection', e => trace.rejected.push(String(e.reason)))
        window.WebSocket = class extends WebSocket {
          constructor(url) {
            const slow = ${JSON.stringify(name)} === 'Bob' && trace.opened === 0
            super(slow ? url+'?slow=1' : url)
            window.__socket = this
            const n = ++trace.opened
            this.addEventListener('close', e => trace.closed.push([n,e.code,e.reason]))
            this.addEventListener('message', e => {
              const m = JSON.parse(e.data)
              if(m.responseType === 'NEW_STATUS') trace.indexes.push([n,m.roomStatus.currentIndex])
            })
          }
          send(msg) {
            trace.sent.push(JSON.parse(msg).operateType)
            super.send(msg)
          }
        }
        const origFetch = window.fetch.bind(window)
        window.fetch = async (url, init) => {
          if (typeof init?.body === 'string' && init.body.includes('"HEARTBEAT"')) {
            if (window.__failNext) {
              window.__failNext = false
              trace.heartbeat.push('offline')
              throw new TypeError('temporary offline')
            }
            const res = await origFetch(url,init)
            trace.heartbeat.push((await res.clone().json()).code)
            return res
          }
          return origFetch(url,init)
        }
'@
$scenario=@'
  const trace = () => bob.evalJs('window.__trace')
  await waitUntil('Bob subscribed', async () => (await trace()).indexes.length)
  const start = performance.now()
  await alice.evalJs("document.querySelectorAll('.queue-item__main')[2].click()")
  await waitUntil('Alice playing track 2', async () => {
    const s = await alice.audioState()
    return s.activeIndex === 2 && !s.paused
  })
  await delay(1050)
  await alice.evalJs("document.querySelectorAll('.queue-item__main')[1].click()")
  await waitUntil('Alice playing track 1', async () => {
    const s = await alice.audioState()
    return s.activeIndex === 1 && !s.paused
  })
  const switchedMs = Math.round(performance.now()-start)
  const before = await trace()
  console.log('before timeout',JSON.stringify({switchedMs,before}))
  assert.equal(before.closed.length,0)
  await waitUntil('Bob overload', async () => (await trace()).closed.length,7000)
  const closedAt = performance.now()
  const recovered = await waitUntil('Bob on shared recording',async () => {
    const [a,b] = await Promise.all([alice.audioState(),bob.audioState()])
    if(a.activeIndex===1 && b.activeIndex===1 && !a.paused && !b.paused && b.src.startsWith('blob:') && b.currentTime>0.15)
      return {alice:a.currentTime,bob:b.currentTime,delta:Math.abs(a.currentTime-b.currentTime)}
  },6000)
  const after = await trace()
  console.log('recovery',JSON.stringify({after,recovered,ms:Math.round(performance.now()-closedAt)}))
  assert.equal(after.closed[0][1],4008)
  assert.equal(after.opened,2)
  assert.deepEqual(after.indexes[0],[1,0])
  assert.deepEqual(after.indexes.find(x=>x[0]===2),[2,1])
  assert(!after.indexes.some(x=>x[1]===2))
  assert.equal(after.heartbeat[0],'0000')
  assert(recovered.delta<1.5)
  assert.deepEqual(after.sent.filter(x=>x!=='HEARTBEAT'),['FIRST_SEND','FIRST_SEND'])
  await bob.evalJs("window.__failNext=true;window.__socket.close(4008,'probe')")
  await waitUntil('one failed heartbeat',async () => (await trace()).heartbeat.includes('offline'))
  await delay(17500)
  const failed=await trace()
  const banner=await bob.evalJs("document.body.innerText.split('\\n').filter(s=>s.includes('重连'))")
  console.log('one network error',JSON.stringify({failed,banner}))
  assert(failed.opened>=3 && failed.indexes.some(x=>x[0]>=3), 'failed heartbeat stranded reconnect')
  assert.deepEqual(failed.rejected,[])
  assert.deepEqual(pageErrors,[])
  console.log('PASS 06c')

'@
$source=$source.Replace('window.__audios = [];', "window.__audios = [];`n"+$instrument)
$start=$source.IndexOf('  // Scenario A:')
$end=$source.LastIndexOf('} finally {')
if($start -lt 0 -or $end -le $start){throw 'missing browser fixture markers'}
($source.Substring(0,$start)+$scenario+"`n"+$source.Substring($end)) | Set-Content benchmarks/rooms/browser06c.mjs
    node benchmarks/rooms/browser06c.mjs
    $code = $LASTEXITCODE
} finally {
    Pop-Location
    $env:JAVA_HOME = $oldJava
}
exit $code
