import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { access, mkdtemp, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { performance } from 'node:perf_hooks'
import { fileURLToPath } from 'node:url'

const modelPath = fileURLToPath(new URL('../../recommendation/artifacts/model-v1.json', import.meta.url))
const datasetPath = fileURLToPath(new URL('../../recommendation/artifacts/time-split-dataset-v1.json', import.meta.url))
const jar = fileURLToPath(new URL('../../backend/target/rooms.jar', import.meta.url))

await access(modelPath)
await access(datasetPath)
await access(jar)

function pct(sorted, p) {
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}

function round4(v) {
  return Math.round(v * 10000) / 10000
}

function clamp01(v) {
  return Math.max(0, Math.min(1, v))
}

// ---------------- Part A: Offline Time-Split Holdout Evaluation ----------------
function runOfflineHoldoutEvaluation(dataset, model) {
  const maxTrainTs = Math.max(...dataset.trainEvents.map(e => e.createdAt))
  const minHoldoutTs = Math.min(...dataset.holdoutEvents.map(e => e.createdAt))
  assert.ok(maxTrainTs <= dataset.splitTs && minHoldoutTs > dataset.splitTs, 'Time split leaked future events into train')

  const catalogById = new Map(dataset.catalog.map(c => [c.id, c]))
  // Only commonly playable (self_hosted) items enter candidate pool in group rooms
  const commonCandidates = dataset.catalog.filter(c => c.sourceKind === 'self_hosted')

  // Build per-user train profiles strictly from effective train events
  const userTrainItems = new Map()
  const userTrainTags = new Map()
  for (const ev of dataset.trainEvents) {
    if (!ev.effectiveForProfile) continue
    const w = ev.eventType === 'FAVORITE' ? 1.5 : 1.0
    if (!userTrainItems.has(ev.userId)) userTrainItems.set(ev.userId, new Map())
    const im = userTrainItems.get(ev.userId)
    im.set(ev.recordingId, (im.get(ev.recordingId) ?? 0) + w)

    const rec = catalogById.get(ev.recordingId)
    if (rec) {
      if (!userTrainTags.has(ev.userId)) userTrainTags.set(ev.userId, new Map())
      const tm = userTrainTags.get(ev.userId)
      for (const t of [...rec.tags, rec.mood]) {
        tm.set(t, (tm.get(t) ?? 0) + w)
      }
    }
  }

  // Build per-user holdout positive sets strictly from future holdout events
  const userHoldoutPos = new Map()
  for (const ev of dataset.holdoutEvents) {
    if (!ev.effectiveForProfile) continue
    if (!userHoldoutPos.has(ev.userId)) userHoldoutPos.set(ev.userId, new Set())
    userHoldoutPos.get(ev.userId).add(ev.recordingId)
  }

  const membersWithoutHoldoutPositives = []
  const evaluatedRoomMembers = []
  for (const room of dataset.rooms) {
    for (const uid of room.memberUserIds) {
      const pos = userHoldoutPos.get(uid)
      if (!pos || pos.size === 0) {
        membersWithoutHoldoutPositives.push({ roomId: room.roomId, anonymousMember: `no_pos_${membersWithoutHoldoutPositives.length + 1}` })
      } else {
        evaluatedRoomMembers.push(uid)
      }
    }
  }

  function contentScore(uid, item) {
    const tm = userTrainTags.get(uid)
    if (!tm || tm.size === 0) return 0.5
    const itemTokens = [...item.tags, item.mood]
    let dot = 0
    for (const t of itemTokens) dot += tm.get(t) ?? 0
    let userNormSq = 0
    for (const v of tm.values()) userNormSq += v * v
    const denom = Math.sqrt(userNormSq * itemTokens.length)
    return denom > 1e-9 ? clamp01(dot / denom) : 0.5
  }

  function itemCfScore(uid, item) {
    const im = userTrainItems.get(uid)
    const neighbors = model.itemCfNeighbors[item.id]
    if (!im || im.size === 0 || !neighbors) return 0.5
    let num = 0
    let den = 0
    for (const [recId, w] of im.entries()) {
      const sim = recId === item.id ? 1.0 : (neighbors[recId] ?? 0)
      if (sim > 0) {
        num += sim * Math.min(1.5, w)
        den += sim
      }
    }
    // BellKor shrinkage (lambda = 1.5) prevents single weak neighbor from beating strong cluster support
    return den > 1e-6 ? clamp01(0.5 + 0.48 * Math.tanh(num / (den + 1.5))) : 0.5
  }

  function vectorScore(uid, item) {
    const im = userTrainItems.get(uid)
    const candVec = model.itemVectors[item.id]
    if (!im || im.size === 0 || !candVec) return 0.5
    const dim = candVec.length
    const centroid = new Array(dim).fill(0)
    let total = 0
    for (const [recId, w] of im.entries()) {
      const v = model.itemVectors[recId]
      if (!v) continue
      for (let d = 0; d < dim; d++) centroid[d] += v[d] * w
      total += w
    }
    if (total <= 1e-6) return 0.5
    let dot = 0, na = 0, nb = 0
    for (let d = 0; d < dim; d++) {
      const a = centroid[d] / total
      const b = candVec[d]
      dot += a * b
      na += a * a
      nb += b * b
    }
    if (na <= 1e-9 || nb <= 1e-9) return 0.5
    return clamp01((dot / (Math.sqrt(na) * Math.sqrt(nb)) + 1) / 2)
  }

  function ndcgAt10(rankedIds, relMap) {
    let dcg = 0
    for (let i = 0; i < Math.min(10, rankedIds.length); i++) {
      const rel = relMap.get(rankedIds[i]) ?? 0
      if (rel > 0) dcg += (Math.pow(2, rel) - 1) / Math.log2(i + 2)
    }
    const idealRels = [...relMap.values()].filter(v => v > 0).sort((a, b) => b - a).slice(0, 10)
    let idcg = 0
    for (let i = 0; i < idealRels.length; i++) {
      idcg += (Math.pow(2, idealRels[i]) - 1) / Math.log2(i + 2)
    }
    return idcg > 0 ? dcg / idcg : 0
  }

  const ROUNDS = 5
  const strategies = [
    'popularity_baseline',
    'content_similarity',
    'item_cf',
    'vector_recall',
    'group_least_misery_hybrid'
  ]

  const summary = {}
  for (const strat of strategies) {
    let totalNdcg = 0
    let ndcgSamples = 0
    const memberHits = new Map(evaluatedRoomMembers.map(u => [u, 0]))
    const roomMinHits = []

    for (const room of dataset.rooms) {
      const activeWithPos = room.memberUserIds.filter(u => (userHoldoutPos.get(u)?.size ?? 0) > 0)
      const relMap = new Map()
      for (const item of commonCandidates) {
        let posCnt = 0
        for (const u of activeWithPos) {
          if (userHoldoutPos.get(u).has(item.id)) posCnt++
        }
        if (posCnt > 0) relMap.set(item.id, posCnt / activeWithPos.length)
      }

      const recentPicked = []
      const memberHistSum = new Map(room.memberUserIds.map(u => [u, 0]))
      const memberHistCnt = new Map(room.memberUserIds.map(u => [u, 0]))

      for (let round = 0; round < ROUNDS; round++) {
        // Compute fairness weights from previous rounds
        const weights = new Map()
        let wSum = 0
        for (const u of room.memberUserIds) {
          const cnt = memberHistCnt.get(u)
          const avg = cnt === 0 ? 0.5 : (memberHistSum.get(u) / cnt)
          const w = 1 + 2.0 * Math.max(0, 1 - avg)
          weights.set(u, w)
          wSum += w
        }
        for (const u of room.memberUserIds) weights.set(u, weights.get(u) / wSum)

        const scored = commonCandidates.map(item => {
          const pop = model.popularity[item.id] ?? 0.45
          const repIdx = recentPicked.indexOf(item.id)
          const repeatPenalty = repIdx === 0 ? 0.25 : (repIdx > 0 && repIdx < 3 ? 0.12 : 0)

          const perMember = new Map()
          let avg = 0
          let postRoundMin = 1
          for (const u of room.memberUserIds) {
            let s
            if (strat === 'popularity_baseline') {
              s = pop
            } else if (strat === 'content_similarity') {
              s = contentScore(u, item)
            } else if (strat === 'item_cf') {
              s = itemCfScore(u, item)
            } else if (strat === 'vector_recall') {
              s = vectorScore(u, item)
            } else {
              // group_least_misery_hybrid: mirrors Java RecommendationService scoring
              const cs = contentScore(u, item)
              const cf = itemCfScore(u, item)
              const vs = vectorScore(u, item)
              s = clamp01(0.28 * cs + 0.27 * cf + 0.40 * vs + 0.05 * pop)
            }
            perMember.set(u, s)
            const w = strat === 'group_least_misery_hybrid' ? weights.get(u) : (1 / room.memberUserIds.length)
            avg += w * s
            const postAvg = (memberHistSum.get(u) + s) / (memberHistCnt.get(u) + 1)
            if (postAvg < postRoundMin) postRoundMin = postAvg
          }

          let score
          if (strat === 'group_least_misery_hybrid') {
            score = 0.45 * avg + 0.55 * postRoundMin - repeatPenalty
          } else if (strat === 'popularity_baseline') {
            score = pop - repeatPenalty * 0.4
          } else {
            score = avg - repeatPenalty
          }
          return { id: item.id, score, perMember }
        })

        // For hybrid strategy, apply per-member min-max scale alignment + submodular coverage reranking
        // mirroring Java rerankWithGroupCoverage (prevents dense genres from starving niche-taste members)
        let top10
        if (strat === 'group_least_misery_hybrid') {
          const pool = [...scored]
          const picked = []
          const minByU = new Map()
          const maxByU = new Map()
          for (const u of room.memberUserIds) {
            let mn = Infinity, mx = -Infinity
            for (const c of pool) {
              const s = c.perMember.get(u) ?? 0.5
              if (s < mn) mn = s
              if (s > mx) mx = s
            }
            minByU.set(u, mn)
            maxByU.set(u, mx)
          }
          const normScore = (cand, u) => {
            const s = cand.perMember.get(u) ?? 0.5
            const span = maxByU.get(u) - minByU.get(u)
            return span > 0.05 ? (s - minByU.get(u)) / span : s
          }

          const memberTopCoverage = new Map(room.memberUserIds.map(u => [u, 0]))
          while (picked.length < 10 && pool.length > 0) {
            let bestIdx = 0
            let bestVal = -Infinity
            const isFirst = picked.length === 0
            for (let i = 0; i < pool.length; i++) {
              const cand = pool[i]
              let val
              if (isFirst) {
                val = cand.score
              } else {
                let maxGain = 0
                let meanNorm = 0
                for (const u of room.memberUserIds) {
                  const ns = normScore(cand, u)
                  meanNorm += ns / room.memberUserIds.length
                  const gain = ns / (1 + 2.5 * memberTopCoverage.get(u))
                  if (gain > maxGain) maxGain = gain
                }
                val = 0.25 * cand.score + 0.15 * meanNorm + 0.60 * maxGain
              }
              if (val > bestVal) {
                bestVal = val
                bestIdx = i
              }
            }
            const chosen = pool.splice(bestIdx, 1)[0]
            picked.push(chosen)
            for (const u of room.memberUserIds) {
              const ns = normScore(chosen, u)
              if (ns >= 0.85) {
                memberTopCoverage.set(u, memberTopCoverage.get(u) + ns)
              }
            }
          }
          top10 = picked
        } else {
          scored.sort((a, b) => b.score - a.score || a.id.localeCompare(b.id))
          top10 = scored.slice(0, 10)
        }

        const top10Ids = top10.map(x => x.id)
        const top10Set = new Set(top10Ids)

        totalNdcg += ndcgAt10(top10Ids, relMap)
        ndcgSamples++

        for (const u of activeWithPos) {
          const posSet = userHoldoutPos.get(u)
          let hit = false
          for (const p of posSet) {
            if (top10Set.has(p)) { hit = true; break }
          }
          if (hit) memberHits.set(u, memberHits.get(u) + 1)
        }

        // Commit top-1 exposure for multi-round fairness
        const winner = top10[0]
        recentPicked.unshift(winner.id)
        for (const u of room.memberUserIds) {
          memberHistSum.set(u, memberHistSum.get(u) + winner.perMember.get(u))
          memberHistCnt.set(u, memberHistCnt.get(u) + 1)
        }
      }

      const rates = activeWithPos.map(u => memberHits.get(u) / ROUNDS)
      roomMinHits.push(Math.min(...rates))
    }

    const allRates = [...memberHits.values()].map(h => h / ROUNDS)
    summary[strat] = {
      ndcgAt10: round4(totalNdcg / ndcgSamples),
      meanMemberHitAt10: round4(allRates.reduce((a, b) => a + b, 0) / allRates.length),
      minMemberHitAt10: round4(Math.min(...allRates)),
      avgRoomMinMemberHitAt10: round4(roomMinHits.reduce((a, b) => a + b, 0) / roomMinHits.length)
    }
  }

  assert.ok(
    summary.group_least_misery_hybrid.ndcgAt10 > summary.popularity_baseline.ndcgAt10,
    'Group hybrid NDCG@10 must outperform popularity baseline'
  )
  assert.ok(
    summary.group_least_misery_hybrid.minMemberHitAt10 >= summary.popularity_baseline.minMemberHitAt10,
    'Group hybrid minMemberHitAt10 must not drop below popularity baseline'
  )

  return {
    datasetVersion: dataset.datasetVersion,
    datasetType: dataset.datasetType,
    realFeedbackEvaluated: false,
    artifactVersion: model.artifactVersion,
    roomsEvaluated: dataset.rooms.length,
    roundsPerRoom: ROUNDS,
    evaluatedMemberCount: evaluatedRoomMembers.length,
    membersWithoutHoldoutPositivesCount: membersWithoutHoldoutPositives.length,
    membersWithoutHoldoutPositives,
    metricsByRanker: summary
  }
}

// ---------------- Part B: Live 3-Member Java Backend + Hot-Cache P95 ----------------
async function req(port, path, { method = 'POST', token, body } = {}) {
  const headers = {}
  if (token) headers.authorization = 'Bearer ' + token
  if (body !== undefined) headers['content-type'] = 'application/json'
  const res = await fetch('http://127.0.0.1:' + port + path, {
    method, headers, body: body !== undefined ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(5000)
  })
  return { status: res.status, json: await res.json() }
}

const dataset = JSON.parse(await readFile(datasetPath, 'utf8'))
const model = JSON.parse(await readFile(modelPath, 'utf8'))
const offlineEval = runOfflineHoldoutEvaluation(dataset, model)
console.log('OFFLINE_HOLDOUT_EVAL ' + JSON.stringify(offlineEval))

const dir = await mkdtemp(join(tmpdir(), 'listen-05-eval-'))
const child = spawn('java', [
  '-Djava.io.tmpdir=' + dir, '-jar', jar, '--server.port=0', '--server.address=127.0.0.1',
  '--spring.datasource.url=jdbc:h2:mem:eval05;MODE=PostgreSQL;DB_CLOSE_DELAY=-1',
  '--app.catalog.storage-dir=' + join(dir, 'catalog'),
  '--app.recommend.model-path=' + modelPath,
  '--app.testing.fault-injection-enabled=true'
], {
  cwd: dir, stdio: ['ignore', 'pipe', 'inherit'],
  env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, TMP: dir, TEMP: dir }
})

const exited = new Promise(resolve => child.once('close', resolve))
const lines = createInterface({ input: child.stdout })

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
  console.log('Java 05 eval pid', child.pid, 'port', port)

  const aLegacy = randomUUID()
  const bLegacy = randomUUID()
  const cLegacy = randomUUID()
  const alice = (await req(port, '/api/auth/session', { body: { nickName: 'AliceLive', legacyLocalId: aLegacy } })).json.data
  const bob = (await req(port, '/api/auth/session', { body: { nickName: 'BobLive', legacyLocalId: bLegacy } })).json.data
  const carol = (await req(port, '/api/auth/session', { body: { nickName: 'CarolLive', legacyLocalId: cLegacy } })).json.data

  const roomId = (await req(port, '/api/room-operate', {
    body: {
      operateType: 'CREATE', nickName: 'AliceLive', roomName: 'rec-live-room',
      roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/base.mp3', title: 'Base' },
      'x-pt-local-id': aLegacy, 'x-pt-stamp': Date.now()
    }
  })).json.data.roomId
  await req(port, '/api/room-operate', { body: { operateType: 'ENTER', roomId, nickName: 'AliceLive', 'x-pt-local-id': aLegacy, 'x-pt-stamp': Date.now() } })
  await req(port, '/api/room-operate', { body: { operateType: 'ENTER', roomId, nickName: 'BobLive', 'x-pt-local-id': bLegacy, 'x-pt-stamp': Date.now() } })
  await req(port, '/api/room-operate', { body: { operateType: 'ENTER', roomId, nickName: 'CarolLive', 'x-pt-local-id': cLegacy, 'x-pt-stamp': Date.now() } })

  // 1. Feedback dedup + host skip isolation + unplayable skip isolation
  const fb1 = await req(port, '/api/recommend/feedback', {
    token: bob.token,
    body: { eventId: 'live-fb-1', roomId, recordingId: 'rec-lantern-guitar', eventType: 'FAVORITE', sourceAttribution: 'SELF' }
  })
  const fb2 = await req(port, '/api/recommend/feedback', {
    token: bob.token,
    body: { eventId: 'live-fb-1', roomId, recordingId: 'rec-lantern-guitar', eventType: 'FAVORITE', sourceAttribution: 'SELF' }
  })
  assert.equal(fb1.json.data.deduplicated, false)
  assert.equal(fb2.json.data.deduplicated, true)

  const skipRes = await req(port, `/api/recommend/rooms/${roomId}/skip`, {
    token: alice.token, body: { recordingId: 'rec-lantern-guitar', eventId: 'host-skip-live' }
  })
  assert.equal(skipRes.json.data.affectedPersonalProfiles, 1)
  assert.equal(skipRes.json.data.isolatedOtherMembers, 2)

  const unplayableSkip = await req(port, '/api/recommend/feedback', {
    token: carol.token,
    body: { eventId: 'live-unplay-1', roomId, recordingId: 'rec-skyline-echo', eventType: 'UNPLAYABLE_SKIP', sourceAttribution: 'UNPLAYABLE' }
  })
  assert.equal(unplayableSkip.json.data.effectiveForProfile, false)

  // 2. Personalization OFF + Clear anti-backfill version check
  await req(port, '/api/recommend/profile', {
    method: 'PUT', token: alice.token,
    body: { personalizationEnabled: true, explicitTags: ['piano', 'classical'], explicitMoods: ['calm'], preferInstrumental: 'INSTRUMENTAL' }
  })
  const preClear = (await req(port, '/api/recommend/profile', { method: 'GET', token: alice.token })).json.data
  await req(port, '/api/recommend/profile', { method: 'PUT', token: alice.token, body: { personalizationEnabled: false } })
  const cleared = (await req(port, '/api/recommend/profile/clear', { token: alice.token })).json.data
  assert.equal(cleared.explicitTags.length, 0)
  assert.equal(Object.keys(cleared.derivedTagWeights).length, 0)
  const staleWrite = await req(port, '/api/recommend/profile', {
    method: 'PUT', token: alice.token,
    body: { explicitTags: ['piano'], expectedVersion: preClear.version }
  })
  assert.equal(staleWrite.status, 409)

  // Re-enable diverse tastes for 3-member demo
  await req(port, '/api/recommend/profile', {
    method: 'PUT', token: alice.token,
    body: { personalizationEnabled: true, explicitTags: ['piano', 'classical'], explicitMoods: ['calm'], preferInstrumental: 'INSTRUMENTAL' }
  })
  await req(port, '/api/recommend/profile', {
    method: 'PUT', token: bob.token,
    body: { personalizationEnabled: true, explicitTags: ['folk', 'acoustic'], explicitMoods: ['warm'], preferInstrumental: 'VOCAL' }
  })
  await req(port, '/api/recommend/profile', {
    method: 'PUT', token: carol.token,
    body: { personalizationEnabled: true, explicitTags: ['electronic', 'coding', 'synth'], explicitMoods: ['focus'], preferInstrumental: 'INSTRUMENTAL' }
  })

  // 3. Three-member voting, withdraw, and leave recomputation
  await req(port, `/api/recommend/rooms/${roomId}/votes`, { token: bob.token, body: { roundId: 'vote-r1', recordingId: 'rec-lantern-guitar' } })
  await req(port, `/api/recommend/rooms/${roomId}/votes`, { token: bob.token, body: { roundId: 'vote-r1', recordingId: 'rec-lantern-guitar' } })
  const votes2 = (await req(port, `/api/recommend/rooms/${roomId}/votes`, { token: carol.token, body: { roundId: 'vote-r1', recordingId: 'rec-lantern-guitar' } })).json.data
  assert.equal(votes2.tallies[0].voteCount, 2)

  const recVoted = (await req(port, `/api/recommend/rooms/${roomId}/candidates`, {
    token: alice.token, body: { roundId: 'vote-r1', topK: 5 }
  })).json.data
  assert.equal(recVoted.candidates[0].recordingId, 'rec-lantern-guitar')
  assert.equal(recVoted.candidates[0].voteCount, 2)

  const afterWithdraw = (await req(port, `/api/recommend/rooms/${roomId}/votes/rec-lantern-guitar?roundId=vote-r1`, {
    method: 'DELETE', token: bob.token
  })).json.data
  assert.equal(afterWithdraw.tallies[0].voteCount, 1)

  // Carol leaves room -> her remaining vote & preference are immediately dropped
  await req(port, '/api/room-operate', { body: { operateType: 'LEAVE', roomId, nickName: 'CarolLive', 'x-pt-local-id': cLegacy, 'x-pt-stamp': Date.now() } })
  const afterLeaveVotes = (await req(port, `/api/recommend/rooms/${roomId}/votes?roundId=vote-r1`, { method: 'GET', token: alice.token })).json.data
  assert.equal(afterLeaveVotes.activeMemberCount, 2)
  assert.equal(afterLeaveVotes.tallies.length, 0)

  const afterLeaveRec = (await req(port, `/api/recommend/rooms/${roomId}/candidates`, {
    token: alice.token, body: { roundId: 'vote-r1', topK: 5 }
  })).json.data
  assert.equal(afterLeaveRec.activeListenerCount, 2)
  assert.ok(afterLeaveRec.candidates.every(c => c.voteCount === 0))

  // 4. Re-enter Carol -> verify NO_COMMON_PLAYABLE + zero privacy leaks + multi-round diversity
  await req(port, '/api/room-operate', { body: { operateType: 'ENTER', roomId, nickName: 'CarolLive', 'x-pt-local-id': cLegacy, 'x-pt-stamp': Date.now() } })
  await req(port, '/api/catalog/grants/netease', { token: alice.token, body: { status: 'AUTHORIZED', entitlement: 'FULL', ttlMs: 60000 } })
  await req(port, '/api/catalog/grants/netease', { token: bob.token, body: { status: 'AUTHORIZED', entitlement: 'FULL', ttlMs: 60000 } })

  const noCommon = (await req(port, `/api/recommend/rooms/${roomId}/candidates`, {
    token: alice.token,
    body: { roundId: 'no-common', sessionRequest: { tags: ['citypop'], excludeTags: ['instrumental', 'folk'] }, topK: 5 }
  })).json.data
  assert.equal(noCommon.candidates.length, 0)
  assert.equal(noCommon.emptyReason, 'NO_COMMON_PLAYABLE')
  assert.equal(noCommon.suggestSelfHostedCatalog, true)

  const multiRoundWinners = []
  let privacyViolations = 0
  for (let r = 1; r <= 4; r++) {
    const resp = (await req(port, `/api/recommend/rooms/${roomId}/candidates`, {
      token: alice.token,
      body: { roundId: `fair-${r}`, topK: 5, commitExposure: true }
    })).json.data
    const raw = JSON.stringify(resp)
    for (const secret of [alice.userId, bob.userId, carol.userId, 'AliceLive', 'BobLive', 'CarolLive', aLegacy, bLegacy, cLegacy]) {
      if (raw.includes(secret)) privacyViolations++
    }
    multiRoundWinners.push({
      round: r,
      topRecordingId: resp.candidates[0].recordingId,
      modelVersion: resp.modelVersion,
      roomReasons: resp.candidates[0].roomReasons
    })
  }
  assert.equal(privacyViolations, 0)
  assert.ok(new Set(multiRoundWinners.map(w => w.topRecordingId)).size >= 3, 'Multi-round Least-Misery should rotate across diverse tastes')

  // 5. Hot-cache recommendation latency sampling (5 rounds x 20 requests = 100 hot requests)
  const benchBody = { roundId: 'bench-hot', topK: 10, commitExposure: false }
  const coldResp = (await req(port, `/api/recommend/rooms/${roomId}/candidates`, { token: alice.token, body: benchBody })).json.data
  assert.equal(coldResp.cacheHit, false)
  assert.equal(coldResp.modelVersion, 'offline-model-v1')

  const roundP95s = []
  const allLatencies = []
  let cacheHits = 0
  for (let round = 0; round < 5; round++) {
    const samples = []
    for (let i = 0; i < 20; i++) {
      const t0 = performance.now()
      const res = await req(port, `/api/recommend/rooms/${roomId}/candidates`, { token: alice.token, body: benchBody })
      const dt = performance.now() - t0
      assert.equal(res.status, 200)
      assert.equal(res.json.data.cacheHit, true)
      cacheHits++
      samples.push(dt)
      allLatencies.push(dt)
    }
    samples.sort((a, b) => a - b)
    roundP95s.push(Number(pct(samples, 95).toFixed(2)))
  }
  allLatencies.sort((a, b) => a - b)
  const overallP50 = Number(pct(allLatencies, 50).toFixed(2))
  const overallP95 = Number(pct(allLatencies, 95).toFixed(2))
  const overallMax = Number(allLatencies[allLatencies.length - 1].toFixed(2))
  assert.ok(overallP95 <= 300, `Hot-cache P95 ${overallP95}ms exceeded 300ms threshold`)

  const liveSummary = {
    liveFlowStatus: 'PASSED',
    modelVersion: coldResp.modelVersion,
    privacyViolations,
    noCommonPlayableHandled: true,
    threeMemberVoteWithdrawLeaveVerified: true,
    hostSkipAndUnplayableIsolated: true,
    clearProfileAntiBackfillVerified: true,
    multiRoundWinners,
    hotCacheLatencyMs: {
      rounds: 5,
      requestsPerRound: 20,
      totalHotRequests: allLatencies.length,
      cacheHits,
      roundP95s,
      p50: overallP50,
      p95: overallP95,
      max: overallMax,
      thresholdP95Ms: 300
    }
  }
  console.log('LIVE_THREE_MEMBER_EVAL ' + JSON.stringify(liveSummary))
} finally {
  lines.close()
  child.kill('SIGTERM')
  await Promise.race([exited, new Promise(r => setTimeout(r, 5000))])
  if (child.exitCode === null) { child.kill('SIGKILL'); await exited }
  await rm(dir, { recursive: true, force: true })
}
