import { roomRepo } from "./repositories"
import { getPlaylistImportData, resolveQueueItemContent, toPlayableQueueItem } from "./music/musicAdapter"
import { normalizeQueue, reconcileQueueCurrent } from "./queueService"
import { appendRoomNotice } from "./roomNoticeService"
import { canImportPlaylist } from "./permissionService"
import { getRoomPlayEpoch, withRoomLock } from "./utils/roomLock"
import { extractFirstHttpUrl, isShortLinkUrl, resolveRedirectUrl } from "./utils/safeFetch"
import type { ContentData, FailedTrack, PlaylistImportProgress, QueueItem, RequestRes, ResToFe, Room, RoomQueue } from "./types"

const IMPORT_DELAY_MIN_MS = 800
const IMPORT_DELAY_MAX_MS = 1500
const MAX_FAILED_TRACK_DETAILS = 50
const MAX_RAW_REASON_LENGTH = 200
const QUEUE_STATUS_BROADCAST_INTERVAL_MS = 5000
const QUEUE_STATUS_BROADCAST_BATCH_SIZE = 10

// Playlist import owns progressive parsing, cancellation, progress broadcasts,
// and failedTracks details. It must never append to deleted rooms or after actor loses permission.
interface PlaylistImportJob {
  roomId: string
  actorClientId?: string
  requireMemberInRoom: boolean
  link: string
  total: number
  parsedCount: number
  successCount: number
  failedCount: number
  failedTracks: FailedTrack[]
  addedCount: number
  running: boolean
  cancelled: boolean
  importedIds: Set<string>
  lastQueueBroadcastAt: number
  addedSinceQueueBroadcast: number
}

type RoomBroadcaster = (roomId: string, data: ResToFe) => void

const activeJobs = new Map<string, PlaylistImportJob>()
let broadcastToRoom: RoomBroadcaster = () => {}

export function setPlaylistImportBroadcaster(fn: RoomBroadcaster): void {
  broadcastToRoom = fn
}

export async function importPlaylistByLink(roomId: string, rawLink: string, actorClientId?: string): Promise<PlaylistImportProgress> {
  const existing = activeJobs.get(roomId)
  if (existing?.running) return toProgress(existing, "progress", "歌单正在导入中")

  let link = extractFirstHttpUrl(rawLink) || rawLink
  if (isShortLinkUrl(link)) {
    try {
      link = await resolveRedirectUrl(link)
    } catch {}
  }

  const res = await getPlaylistImportData(link)
  if (!res || res.code !== "0000" || !res.data?.items.length) {
    return {
      status: "failed",
      roomId,
      link,
      total: 0,
      parsedCount: 0,
      successCount: 0,
      failedCount: 0,
      addedCount: 0,
      message: res?.showMsg || "歌单解析失败，请更换链接或稍后再试。"
    }
  }

  return startPlaylistImport({
    roomId,
    actorClientId,
    requireMemberInRoom: Boolean(actorClientId),
    link: res.data.link,
    items: res.data.items
  })
}

export function startPlaylistImport(input: {
  roomId: string
  actorClientId?: string
  requireMemberInRoom?: boolean
  link: string
  items: QueueItem[]
  importedItemIds?: string[]
}): PlaylistImportProgress {
  const existing = activeJobs.get(input.roomId)
  if (existing?.running) return toProgress(existing, "progress", "歌单正在导入中")

  const importedIds = new Set(input.importedItemIds || [])
  const initialCount = importedIds.size
  const job: PlaylistImportJob = {
    roomId: input.roomId,
    actorClientId: input.actorClientId,
    requireMemberInRoom: Boolean(input.requireMemberInRoom),
    link: input.link,
    total: input.items.length,
    parsedCount: initialCount,
    successCount: initialCount,
    failedCount: 0,
    failedTracks: [],
    addedCount: initialCount,
    running: true,
    cancelled: false,
    importedIds,
    lastQueueBroadcastAt: 0,
    addedSinceQueueBroadcast: 0
  }

  activeJobs.set(input.roomId, job)
  broadcastProgress(
    job,
    "started",
    job.successCount > 0 ? `已加入 ${job.addedCount} 首，剩余歌曲后台加载中` : "正在导入歌单"
  )
  broadcastNotice(job.roomId, "开始导入歌单")
  void runPlaylistImport(job, input.items)
  return toProgress(job, "started", "歌单已开始导入")
}

export function cancelPlaylistImport(roomId: string): RequestRes<PlaylistImportProgress> {
  const job = activeJobs.get(roomId)
  if (!job || !job.running) {
    return {
      code: "0000",
      showMsg: "当前房间没有正在运行的导入任务",
      data: {
        status: "cancelled",
        roomId,
        link: "",
        total: 0,
        parsedCount: 0,
        successCount: 0,
        failedCount: 0,
        addedCount: 0,
        message: "当前房间没有正在运行的导入任务"
      }
    }
  }

  job.cancelled = true
  job.running = false
  const progress = toProgress(job, "cancelled", `导入已取消：已加入 ${job.addedCount} 首，已解析 ${job.parsedCount}/${job.total}`)
  broadcastToRoom(roomId, {
    responseType: "PLAYLIST_IMPORT_PROGRESS",
    playlistImportProgress: progress
  })
  broadcastNotice(roomId, `导入已取消：已加入 ${job.addedCount} 首，失败 ${job.failedCount} 首`)
  return {
    code: "0000",
    showMsg: "已取消导入任务",
    data: progress
  }
}

export function stopPlaylistImportForRoom(roomId: string): boolean {
  const job = activeJobs.get(roomId)
  if (!job) return false
  job.cancelled = true
  job.running = false
  activeJobs.delete(roomId)
  return true
}

export function getPlaylistImportProgress(roomId: string): PlaylistImportProgress | undefined {
  const job = activeJobs.get(roomId)
  if (!job) return undefined
  return toProgress(job, job.cancelled ? "cancelled" : "progress", job.cancelled ? "导入已取消" : "歌单正在导入中")
}

async function runPlaylistImport(job: PlaylistImportJob, items: QueueItem[]): Promise<void> {
  try {
    for (const item of items) {
      if (job.cancelled || !job.running) break
      if (job.importedIds.has(item.id)) continue

      const room = await roomRepo.get(job.roomId)
      if (!isJobAuthorizedForRoom(job, room)) {
        abortUnauthorizedJob(job, room)
        break
      }
      if (room && roomHasQueueItem(room, item)) {
        job.importedIds.add(item.id)
        job.parsedCount += 1
        job.successCount += 1
        job.addedCount += 1
        broadcastProgress(job, "progress", progressMessage(job))
        continue
      }

      await sleep(randomDelay())
      if (job.cancelled || !job.running) break
      const preResolveRoom = await roomRepo.get(job.roomId)
      if (!isJobAuthorizedForRoom(job, preResolveRoom)) {
        abortUnauthorizedJob(job, preResolveRoom)
        break
      }

      try {
        const content = await resolveQueueItemContent(item)
        if (job.cancelled || !job.running) break

        job.parsedCount += 1
        if (!content?.audioUrl) {
          recordImportFailure(job, item, "歌曲可能需要会员或版权受限", "play url empty")
          broadcastProgress(job, "progress", progressMessage(job))
          continue
        }

        const playable = toPlayableQueueItem(item, content)
        const appendResult = await appendQueueItemLocked(job, playable)
        if (appendResult === "unauthorized") {
          break
        }
        if (appendResult === "added") {
          job.importedIds.add(item.id)
          job.successCount += 1
          job.addedCount += 1
          job.addedSinceQueueBroadcast += 1
          await maybeBroadcastQueue(job)
        } else {
          job.importedIds.add(item.id)
          job.successCount += 1
        }
        broadcastProgress(job, "progress", progressMessage(job))
      } catch (err) {
        job.parsedCount += 1
        recordImportFailure(job, item, normalizeImportFailureReason(err), err)
        broadcastProgress(job, "progress", progressMessage(job))
      }
    }

    if (!job.cancelled) {
      const latestRoom = await roomRepo.get(job.roomId)
      if (isJobAuthorizedForRoom(job, latestRoom)) {
        job.running = false
        await maybeBroadcastQueue(job, true)
        broadcastProgress(job, "completed", `导入完成：成功 ${job.successCount} 首，失败 ${job.failedCount} 首`)
        broadcastNotice(job.roomId, `导入完成：成功 ${job.successCount} 首，失败 ${job.failedCount} 首`)
      }
    }
  } finally {
    if (activeJobs.get(job.roomId) === job) {
      activeJobs.delete(job.roomId)
    }
  }
}

function isJobAuthorizedForRoom(job: PlaylistImportJob, room?: Room): boolean {
  if (!room || room.oState !== "OK") return false
  if (!job.actorClientId) return true
  if (job.requireMemberInRoom) {
    const inRoom = (room.participants || []).some(p => p.nonce === job.actorClientId)
    if (!inRoom) return false
  }
  return canImportPlaylist(room, job.actorClientId)
}

function abortUnauthorizedJob(job: PlaylistImportJob, room?: Room): void {
  if (job.cancelled) return
  job.cancelled = true
  job.running = false
  if (room && room.oState === "OK") {
    broadcastProgress(job, "cancelled", "发起人已离房或失去导入权限，已停止后续导入")
    broadcastNotice(job.roomId, "发起人已离房或失去导入权限，歌单导入已停止")
  }
}

async function appendQueueItemLocked(job: PlaylistImportJob, item: QueueItem): Promise<"added" | "duplicate" | "unauthorized"> {
  return withRoomLock(job.roomId, async () => {
    if (job.cancelled || !job.running) return "unauthorized"
    const room = await roomRepo.get(job.roomId)
    if (!isJobAuthorizedForRoom(job, room) || !room) {
      abortUnauthorizedJob(job, room)
      return "unauthorized"
    }

    const baseQueue: RoomQueue = normalizeQueue(room.queue)
      || { items: [contentToQueueItem(room.content)], currentIndex: 0, playMode: "sequence" }

    if (baseQueue.items.some(existing => sameQueueItem(existing, item))) return "duplicate"

    const queue = reconcileQueueCurrent(baseQueue, { ...baseQueue, items: [...baseQueue.items, item] })

    await roomRepo.update(job.roomId, { queue })
    return "added"
  })
}

function broadcastQueue(roomId: string, room: Room): void {
  broadcastToRoom(roomId, {
    responseType: "NEW_STATUS",
    roomStatus: {
      roomId,
      content: room.content,
      playStatus: room.playStatus,
      speedRate: room.speedRate,
      contentStamp: room.contentStamp,
      operateStamp: room.operateStamp,
      playEpoch: getRoomPlayEpoch(roomId),
      operator: room.operator,
      queue: room.queue,
      currentIndex: room.queue?.currentIndex,
      currentItemId: room.queue?.currentItemId,
      playMode: room.queue?.playMode
    }
  })
}

function broadcastProgress(job: PlaylistImportJob, status: PlaylistImportProgress["status"], message: string): void {
  broadcastToRoom(job.roomId, {
    responseType: "PLAYLIST_IMPORT_PROGRESS",
    playlistImportProgress: toProgress(job, status, message)
  })
}

async function maybeBroadcastQueue(job: PlaylistImportJob, force = false): Promise<void> {
  if (!force) {
    const now = Date.now()
    const withinInterval = now - job.lastQueueBroadcastAt < QUEUE_STATUS_BROADCAST_INTERVAL_MS
    if (withinInterval && job.addedSinceQueueBroadcast < QUEUE_STATUS_BROADCAST_BATCH_SIZE) return
  }

  if (job.addedSinceQueueBroadcast < 1 && !force) return
  const latest = await roomRepo.get(job.roomId)
  if (latest?.queue) broadcastQueue(job.roomId, latest)
  job.lastQueueBroadcastAt = Date.now()
  job.addedSinceQueueBroadcast = 0
}

function broadcastNotice(roomId: string, content: string): void {
  const notice = appendRoomNotice({ roomId, type: "playlist_import", content })
  broadcastToRoom(roomId, {
    responseType: "ROOM_NOTICE",
    roomNotice: notice
  })
}

async function isRoomImportable(roomId: string): Promise<boolean> {
  const room = await roomRepo.get(roomId)
  return Boolean(room && room.oState === "OK")
}

function toProgress(job: PlaylistImportJob, status: PlaylistImportProgress["status"], message: string): PlaylistImportProgress {
  return {
    status,
    roomId: job.roomId,
    link: job.link,
    total: job.total,
    parsedCount: Math.min(job.parsedCount, job.total),
    successCount: job.successCount,
    failedCount: job.failedCount,
    addedCount: job.addedCount,
    message,
    ...(job.failedTracks.length ? { failedTracks: job.failedTracks } : {})
  }
}

function progressMessage(job: PlaylistImportJob): string {
  return `已加入 ${job.addedCount} 首，已解析 ${Math.min(job.parsedCount, job.total)}/${job.total}，失败 ${job.failedCount} 首`
}

function contentToQueueItem(content: ContentData): QueueItem {
  return {
    id: `${content.sourceType || "current"}:${content.linkUrl || content.audioUrl}`,
    sourceType: content.sourceType || "audio",
    title: content.title || content.seriesName || "当前音频",
    artist: content.seriesName || "",
    imageUrl: content.imageUrl || "",
    linkUrl: content.linkUrl || "",
    audioUrl: content.audioUrl
  }
}

function sameQueueItem(a: QueueItem, b: QueueItem): boolean {
  if (a.id && b.id && a.id === b.id) return true
  if (a.sourceType && b.sourceType && a.resourceId && b.resourceId) {
    return a.sourceType === b.sourceType && a.resourceId === b.resourceId
  }
  return Boolean(a.audioUrl && b.audioUrl && a.audioUrl === b.audioUrl)
}

function roomHasQueueItem(room: Room, item: QueueItem): boolean {
  return Boolean(room.queue?.items.some(existing => sameQueueItem(existing, item)))
}

function recordImportFailure(job: PlaylistImportJob, item: QueueItem, reason: string, rawReason?: unknown): void {
  job.failedCount += 1
  if (job.failedTracks.length >= MAX_FAILED_TRACK_DETAILS) return

  job.failedTracks.push({
    title: cleanFailureText(item.title),
    artist: cleanFailureText(item.artist),
    source: cleanFailureText(item.linkUrl || item.resourceId || item.sourceType || item.id),
    reason: cleanFailureText(reason) || "未知错误",
    rawReason: getRawReason(rawReason)
  })
}

function normalizeImportFailureReason(error: unknown, fallback: string = "未知错误"): string {
  const raw = (getRawReason(error) || "").toLowerCase()
  if (!raw) return fallback
  if (/econn|etimedout|timeout|network|socket|enotfound|eai_again|axios|fetch/.test(raw)) {
    return "网络请求失败"
  }
  if (/unsupported|not supported|platform|暂不支持/.test(raw)) {
    return "平台暂不支持"
  }
  if (/parse|invalid url|invalid link|无法解析|解析失败/.test(raw)) {
    return "无法解析歌曲链接"
  }
  if (/eacces|enospc|write|save|保存/.test(raw)) {
    return "服务器保存失败"
  }
  return fallback
}

function getRawReason(error: unknown): string | undefined {
  const raw = rawReasonText(error)
  if (!raw) return undefined
  return raw.replace(/\s+/g, " ").trim().slice(0, MAX_RAW_REASON_LENGTH)
}

function rawReasonText(error: unknown): string {
  if (!error) return ""
  if (typeof error === "string") return error
  if (error instanceof Error) return error.message || error.name
  if (typeof error === "object") {
    const data = error as Record<string, unknown>
    const parts = [data.code, data.message, data.status, data.statusText]
      .map(value => typeof value === "string" || typeof value === "number" ? String(value) : "")
      .filter(Boolean)
    if (parts.length) return parts.join(" ")
  }
  return String(error)
}

function cleanFailureText(value?: string): string | undefined {
  if (typeof value !== "string") return undefined
  const text = value.trim()
  return text || undefined
}

function randomDelay(): number {
  return IMPORT_DELAY_MIN_MS + Math.floor(Math.random() * (IMPORT_DELAY_MAX_MS - IMPORT_DELAY_MIN_MS + 1))
}

function sleep(ms: number): Promise<void> {
  return new Promise(resolve => setTimeout(resolve, ms))
}
