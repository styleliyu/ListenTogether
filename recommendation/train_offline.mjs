import { mkdir, writeFile } from 'node:fs/promises'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = dirname(fileURLToPath(import.meta.url))
const ARTIFACTS_DIR = join(__dirname, 'artifacts')

// Deterministic PRNG (Mulberry32) so offline artifacts and holdout splits are 100% reproducible.
function mulberry32(seed) {
  let a = seed >>> 0
  return () => {
    a |= 0
    a = (a + 0x6d2b79f5) | 0
    let t = Math.imul(a ^ (a >>> 15), 1 | a)
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

const FEATURE_AXES = [
  'instrumental', 'coding', 'ambient', 'piano', 'folk', 'pop', 'jazz', 'electronic'
]

function buildCatalog() {
  const demo = [
    { id: 'rec-midnight-rain-studio', title: 'Midnight Rain', artist: 'Quiet Studio Ensemble', tags: ['instrumental', 'night', 'coding', 'ambient', 'lo-fi', 'synth'], mood: 'calm', instrumental: true, cluster: 'lofi_coding', sourceKind: 'self_hosted' },
    { id: 'rec-midnight-rain-live', title: 'Midnight Rain (Live)', artist: 'Quiet Studio Ensemble', tags: ['instrumental', 'night', 'live', 'ambient'], mood: 'calm', instrumental: true, cluster: 'ambient_sleep', sourceKind: 'self_hosted' },
    { id: 'rec-quiet-harbor', title: 'Quiet Harbor', artist: 'Night Desk Trio', tags: ['instrumental', 'night', 'coding', 'lo-fi', 'ambient', 'guitar'], mood: 'focus', instrumental: true, cluster: 'lofi_coding', sourceKind: 'self_hosted' },
    { id: 'rec-neon-terminal', title: 'Neon Terminal', artist: 'Circuit Lo-Fi', tags: ['instrumental', 'night', 'coding', 'electronic', 'synth'], mood: 'focus', instrumental: true, cluster: 'lofi_coding', sourceKind: 'self_hosted' },
    { id: 'rec-ivory-nocturne', title: 'Ivory Nocturne', artist: 'Clara Keys', tags: ['instrumental', 'night', 'piano', 'classical'], mood: 'calm', instrumental: true, cluster: 'piano_classical', sourceKind: 'self_hosted' },
    { id: 'rec-lantern-guitar', title: 'Lantern Drift', artist: 'Warm Strings', tags: ['vocal', 'folk', 'acoustic', 'guitar', 'warm'], mood: 'warm', instrumental: false, cluster: 'folk_acoustic', sourceKind: 'self_hosted' },
    { id: 'rec-skyline-echo', title: 'Skyline Echo', artist: 'Platform Demo Artist', tags: ['vocal', 'pop', 'night', 'citypop'], mood: 'upbeat', instrumental: false, cluster: 'citypop_upbeat', sourceKind: 'platform' }
  ]

  const specs = [
    { cluster: 'lofi_coding', mood: 'focus', instrumental: true, tags: ['instrumental', 'night', 'coding', 'lo-fi', 'electronic'], count: 6, artists: ['Circuit Lo-Fi', 'Desk Tape', 'Soft Pulse'] },
    { cluster: 'piano_classical', mood: 'calm', instrumental: true, tags: ['instrumental', 'piano', 'classical', 'night'], count: 6, artists: ['Clara Keys', 'Atelier Piano', 'Nocturne Lab'] },
    { cluster: 'folk_acoustic', mood: 'warm', instrumental: false, tags: ['vocal', 'folk', 'acoustic', 'guitar', 'warm'], count: 6, artists: ['Warm Strings', 'Harbor Folk', 'Cedar Voice'] },
    { cluster: 'citypop_upbeat', mood: 'upbeat', instrumental: false, tags: ['vocal', 'pop', 'citypop', 'electronic', 'night'], count: 6, artists: ['Metro Pop', 'Neon Avenue', 'City Lights'] },
    { cluster: 'ambient_sleep', mood: 'calm', instrumental: true, tags: ['instrumental', 'ambient', 'night', 'calm'], count: 5, artists: ['Quiet Horizon', 'Still Water'] },
    { cluster: 'jazz_warm', mood: 'warm', instrumental: true, tags: ['instrumental', 'jazz', 'piano', 'warm', 'night'], count: 4, artists: ['Velvet Quartet', 'Midnight Brass'] }
  ]

  const extra = []
  let seq = 100
  for (const sp of specs) {
    for (let i = 0; i < sp.count; i++) {
      seq++
      extra.push({
        id: `rec-sim-${seq}`,
        title: `${sp.cluster.replace('_', ' ')} #${i + 1}`,
        artist: sp.artists[i % sp.artists.length],
        tags: sp.tags,
        mood: sp.mood,
        instrumental: sp.instrumental,
        cluster: sp.cluster,
        sourceKind: 'self_hosted'
      })
    }
  }
  return [...demo, ...extra]
}

function buildSyntheticDataset(catalog) {
  const rng = mulberry32(20261214)
  const byCluster = new Map()
  for (const item of catalog) {
    if (!byCluster.has(item.cluster)) byCluster.set(item.cluster, [])
    byCluster.get(item.cluster).push(item)
  }

  // 8 three-member rooms with intentionally diverse tastes + 1 extra user with no holdout positives in 2 rooms
  const clusterNames = ['lofi_coding', 'piano_classical', 'folk_acoustic', 'citypop_upbeat', 'ambient_sleep', 'jazz_warm']
  const users = []
  const rooms = []
  for (let r = 0; r < 8; r++) {
    const roomId = `sim-room-${r + 1}`
    const c1 = clusterNames[r % clusterNames.length]
    const c2 = clusterNames[(r + 1) % clusterNames.length]
    const c3 = clusterNames[(r + 2) % clusterNames.length]
    const members = [
      { userId: `sim-u-${r + 1}-a`, primary: c1, secondary: clusterNames[(r + 3) % clusterNames.length], noHoldoutPositive: false },
      { userId: `sim-u-${r + 1}-b`, primary: c2, secondary: clusterNames[(r + 4) % clusterNames.length], noHoldoutPositive: false },
      { userId: `sim-u-${r + 1}-c`, primary: c3, secondary: c1, noHoldoutPositive: r >= 6 } // 2 cold-start/zero-holdout members
    ]
    users.push(...members)
    rooms.push({ roomId, memberUserIds: members.map(m => m.userId) })
  }

  // Add 18 mainstream background listeners who strongly inflate citypop_upbeat popularity
  // (so naive popularity baseline overwhelmingly recommends citypop and hurts minority-taste room members!)
  const mainstreamUsers = []
  for (let i = 0; i < 18; i++) {
    mainstreamUsers.push({ userId: `sim-mainstream-${i + 1}`, primary: 'citypop_upbeat', secondary: 'lofi_coding', noHoldoutPositive: false })
  }

  const allUsers = [...users, ...mainstreamUsers]
  const events = []
  const baseTs = 1700000000000
  const splitTs = baseTs + 75 * 3600 * 1000 // First 75h = train, next 25h = future holdout
  let evSeq = 1

  for (const u of allUsers) {
    const primaryItems = byCluster.get(u.primary)
    const secondaryItems = byCluster.get(u.secondary)

    // Train events (t in [baseTs, splitTs])
    const trainCount = u.userId.startsWith('sim-mainstream') ? 10 : 12
    for (let k = 0; k < trainCount; k++) {
      const pool = k < Math.floor(trainCount * 0.75) ? primaryItems : secondaryItems
      const item = pool[Math.floor(rng() * pool.length)]
      const ts = baseTs + Math.floor(rng() * (splitTs - baseTs - 1000))
      const evType = rng() < 0.3 ? 'FAVORITE' : 'PLAY_COMPLETE'
      events.push({
        eventId: `ev-${evSeq++}`,
        userId: u.userId,
        actorUserId: u.userId,
        recordingId: item.id,
        eventType: evType,
        sourceAttribution: 'SELF',
        effectiveForProfile: true,
        createdAt: ts
      })
    }

    // Inject non-personal noise events (host skip / unplayable skip) that MUST be ignored by training
    const noiseItem = primaryItems[0]
    events.push({
      eventId: `ev-${evSeq++}`,
      userId: u.userId,
      actorUserId: 'other-host',
      recordingId: noiseItem.id,
      eventType: 'OTHER_ACTOR_SKIP',
      sourceAttribution: 'OTHER_ACTOR',
      effectiveForProfile: false,
      createdAt: baseTs + 10000
    })
    events.push({
      eventId: `ev-${evSeq++}`,
      userId: u.userId,
      actorUserId: u.userId,
      recordingId: 'rec-skyline-echo',
      eventType: 'UNPLAYABLE_SKIP',
      sourceAttribution: 'UNPLAYABLE',
      effectiveForProfile: false,
      createdAt: baseTs + 20000
    })

    // Holdout future events (t > splitTs) for room users (except explicit noHoldoutPositive users)
    if (!u.userId.startsWith('sim-mainstream') && !u.noHoldoutPositive) {
      const holdoutPool = [...primaryItems, ...secondaryItems.slice(0, 2)]
      const chosen = new Set()
      let guard = 0
      while (chosen.size < 4 && guard < 30) {
        guard++
        const item = holdoutPool[Math.floor(rng() * holdoutPool.length)]
        if (item.sourceKind !== 'self_hosted') continue
        chosen.add(item.id)
      }
      let offset = 1
      for (const recId of chosen) {
        events.push({
          eventId: `ev-${evSeq++}`,
          userId: u.userId,
          actorUserId: u.userId,
          recordingId: recId,
          eventType: 'PLAY_COMPLETE',
          sourceAttribution: 'SELF',
          effectiveForProfile: true,
          createdAt: splitTs + offset * 3600 * 1000
        })
        offset++
      }
    }
  }

  events.sort((a, b) => a.createdAt - b.createdAt)
  return { splitTs, rooms, users, events }
}

function trainOfflineArtifact(catalog, trainEvents) {
  const effectiveTrain = trainEvents.filter(e => e.effectiveForProfile)

  // 1. Popularity prior (strictly from effective train events)
  const rawPop = new Map()
  for (const item of catalog) rawPop.set(item.id, 0)
  for (const ev of effectiveTrain) {
    const w = ev.eventType === 'FAVORITE' ? 1.5 : 1.0
    rawPop.set(ev.recordingId, (rawPop.get(ev.recordingId) ?? 0) + w)
  }
  const maxPop = Math.max(1, ...rawPop.values())
  const popularity = {}
  for (const [id, v] of rawPop.entries()) {
    popularity[id] = Number((0.15 + 0.85 * (v / maxPop)).toFixed(4))
  }

  // 2. ItemCF cosine similarity matrix (strictly from effective train user-item matrix)
  const itemUsers = new Map()
  for (const ev of effectiveTrain) {
    if (!itemUsers.has(ev.recordingId)) itemUsers.set(ev.recordingId, new Map())
    const m = itemUsers.get(ev.recordingId)
    const w = ev.eventType === 'FAVORITE' ? 1.5 : 1.0
    m.set(ev.userId, (m.get(ev.userId) ?? 0) + w)
  }

  const itemNorms = new Map()
  for (const [recId, uMap] of itemUsers.entries()) {
    let s = 0
    for (const v of uMap.values()) s += v * v
    itemNorms.set(recId, Math.sqrt(s))
  }

  const itemCfNeighbors = {}
  for (const itemA of catalog) {
    const uA = itemUsers.get(itemA.id)
    if (!uA || uA.size === 0) {
      itemCfNeighbors[itemA.id] = {}
      continue
    }
    const sims = []
    const normA = itemNorms.get(itemA.id)
    for (const itemB of catalog) {
      if (itemA.id === itemB.id) continue
      const uB = itemUsers.get(itemB.id)
      if (!uB || uB.size === 0) continue
      let dot = 0
      for (const [uid, val] of uA.entries()) {
        const vb = uB.get(uid)
        if (vb) dot += val * vb
      }
      if (dot > 0) {
        const sim = dot / (normA * itemNorms.get(itemB.id))
        sims.push([itemB.id, Number(sim.toFixed(4))])
      }
    }
    sims.sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
    const top = {}
    for (const [id, s] of sims.slice(0, 12)) top[id] = s
    itemCfNeighbors[itemA.id] = top
  }

  // 3. Dense 8-dim normalized item vectors (content axes + train co-occurrence smoothing)
  const rawContentVec = new Map()
  for (const item of catalog) {
    const tagSet = new Set([...item.tags, item.mood])
    const vec = FEATURE_AXES.map(axis => {
      if (axis === 'instrumental') return item.instrumental ? 1.0 : 0.0
      if (axis === 'coding') return (tagSet.has('coding') || tagSet.has('lo-fi')) ? 1.0 : 0.0
      if (axis === 'ambient') return (tagSet.has('ambient') || tagSet.has('calm')) ? 1.0 : 0.0
      if (axis === 'piano') return (tagSet.has('piano') || tagSet.has('classical')) ? 1.0 : 0.0
      if (axis === 'folk') return (tagSet.has('folk') || tagSet.has('acoustic') || tagSet.has('guitar')) ? 1.0 : 0.0
      if (axis === 'pop') return (tagSet.has('pop') || tagSet.has('citypop') || tagSet.has('upbeat')) ? 1.0 : 0.0
      if (axis === 'jazz') return (tagSet.has('jazz') || tagSet.has('warm')) ? 1.0 : 0.0
      if (axis === 'electronic') return (tagSet.has('electronic') || tagSet.has('synth')) ? 1.0 : 0.0
      return 0.0
    })
    rawContentVec.set(item.id, vec)
  }

  const itemVectors = {}
  for (const item of catalog) {
    const base = [...rawContentVec.get(item.id)]
    const neighbors = itemCfNeighbors[item.id] || {}
    for (const [nid, sim] of Object.entries(neighbors)) {
      const nv = rawContentVec.get(nid)
      if (!nv) continue
      for (let d = 0; d < base.length; d++) {
        base[d] += 0.25 * sim * nv[d]
      }
    }
    const norm = Math.sqrt(base.reduce((acc, x) => acc + x * x, 0)) || 1
    itemVectors[item.id] = base.map(x => Number((x / norm).toFixed(4)))
  }

  return {
    artifactVersion: 'offline-model-v1',
    datasetType: 'synthetic_time_split',
    realFeedbackEvaluated: false,
    generatedAt: new Date().toISOString(),
    catalogSize: catalog.length,
    effectiveTrainEventCount: effectiveTrain.length,
    ignoredNoiseEventCount: trainEvents.length - effectiveTrain.length,
    popularity,
    itemCfNeighbors,
    itemVectors
  }
}

const catalog = buildCatalog()
const dataset = buildSyntheticDataset(catalog)
const trainEvents = dataset.events.filter(e => e.createdAt <= dataset.splitTs)
const holdoutEvents = dataset.events.filter(e => e.createdAt > dataset.splitTs)
const artifact = trainOfflineArtifact(catalog, trainEvents)

await mkdir(ARTIFACTS_DIR, { recursive: true })
const modelPath = join(ARTIFACTS_DIR, 'model-v1.json')
const datasetPath = join(ARTIFACTS_DIR, 'time-split-dataset-v1.json')
await writeFile(modelPath, JSON.stringify(artifact, null, 2), 'utf8')
await writeFile(datasetPath, JSON.stringify({
  datasetVersion: 'synthetic-time-split-v1',
  datasetType: 'synthetic_time_split',
  realFeedbackEvaluated: false,
  splitTs: dataset.splitTs,
  catalog,
  rooms: dataset.rooms,
  trainEvents,
  holdoutEvents
}, null, 2), 'utf8')

console.log(JSON.stringify({
  status: 'OK',
  artifactVersion: artifact.artifactVersion,
  modelPath,
  datasetPath,
  catalogSize: catalog.length,
  rooms: dataset.rooms.length,
  trainEvents: trainEvents.length,
  effectiveTrainEvents: artifact.effectiveTrainEventCount,
  ignoredNoiseEvents: artifact.ignoredNoiseEventCount,
  holdoutEvents: holdoutEvents.length
}))
