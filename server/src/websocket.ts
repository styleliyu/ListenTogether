import type { IncomingMessage, Server as HttpServer } from "http"
import { WebSocketServer } from "ws"
import { env } from "./config/env"
import { roomRepo } from "./repositories"
import { resolveQueueItemContent } from "./music/musicAdapter"
import { getPlaylistImportProgress, importPlaylistByLink, setPlaylistImportBroadcaster } from "./playlistImport"
import { buildPlaybackUpdate, canOperatePlayer, shouldIgnoreRapidSameOperator } from "./playbackService"
import { buildQueueRoomStatus, canOperateQueue, contentToQueueItem, getNextQueueIndex, getSkipQueueIndex, isPlayMode, moveQueueItemAfterCurrent, normalizeQueue, reconcileQueueCurrent, removeQueueItem, sanitizeQueueItems } from "./queueService"
import { broadcaster } from "./websocket/broadcaster"
import { isAllowedWsOrigin } from "./websocket/originGuard"
import { DEFAULT_ROOM_CONFIG, canControlPlayback, canImportPlaylist, normalizeRoomConfig } from "./permissionService"
import { appendChatMessage, checkChatRateLimit, getChatHistory, normalizeChatContent } from "./chatService"
import { appendRoomNotice, getRoomNoticeHistory } from "./roomNoticeService"
import { bumpRoomPlayEpoch, getRoomPlayEpoch, withRoomLock } from "./utils/roomLock"
import { extractFirstHttpUrl } from "./utils/safeFetch"
import type {
  ContentData,
  Participant,
  QueueItem,
  ReqAppendQueue,
  ReqChatSend,
  ReqImportPlaylist,
  PtWebSocket,
  ReqAdvanceQueue,
  ReqBase,
  ReqOperatePlayer,
  ReqQueuePlayNext,
  ReqQueueRemoveItem,
  ReqQueueSkipCurrent,
  ReqSetPlayMode,
  ReqSetQueueIndex,
  Room,
  RoomConfig,
  RoomNoticeType,
  RoomQueue,
  SpeedRate
} from "./types"

const LAZY_RESOLVE_ROOM_INTERVAL_MS = 2000
const LAZY_RESOLVE_FAIL_COOLDOWN_MS = 30 * 1000
const STALE_PAUSE_AFTER_QUEUE_SWITCH_MS = 2500
const MIN_LEGACY_AUTO_ADVANCE_MS = 1500
const defaultRoomCfg: RoomConfig = DEFAULT_ROOM_CONFIG

const lazyResolveRoomStamps = new Map<string, number>()
const lazyResolveFailCache = new Map<string, number>()
const queueSwitchPauseGuards = new Map<string, { guestId: string; until: number }>()
const lastAutoAdvanceStamps = new Map<string, number>()

export { isAllowedWsOrigin }

export function setupWebSocket(server: HttpServer): WebSocketServer {
  const wss = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 })
  setPlaylistImportBroadcaster((roomId, data) => {
    if (data.responseType === "PLAYLIST_IMPORT_PROGRESS" && data.playlistImportProgress) {
      broadcaster.broadcastPlaylistImportProgress(roomId, data.playlistImportProgress)
      return
    }
    broadcaster.broadcastToRoom(roomId, data)
  })

  server.on("upgrade", (request: IncomingMessage, socket, head) => {
    let pathname = ""
    try {
      pathname = new URL(request.url || "", `http://${request.headers.host || "localhost"}`).pathname
    } catch {
      socket.destroy()
      return
    }
    if (pathname !== "/ws") return

    const originHeader = typeof request.headers.origin === "string" ? request.headers.origin : undefined
    const hostHeader = typeof request.headers.host === "string" ? request.headers.host : undefined
    if (!isAllowedWsOrigin(originHeader, hostHeader, env.corsOrigin)) {
      socket.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n")
      socket.destroy()
      return
    }

    wss.handleUpgrade(request, socket, head, ws => {
      wss.emit("connection", ws, request)
    })
  })

  wss.on("connection", ws => {
    const socket = ws as PtWebSocket
    socket.createStamp = Date.now()
    broadcaster.add(socket)
    broadcaster.send(socket, { responseType: "CONNECTED" })

    socket.on("message", data => {
      void handleMessage(socket, data).catch(err => {
        console.error("WebSocket message handler error", err instanceof Error ? err.message : err)
      })
    })
    socket.on("close", () => {
      broadcaster.remove(socket)
    })
    socket.on("error", err => {
      console.error("WebSocket error", err)
      broadcaster.remove(socket)
    })
  })

  return wss
}

async function handleMessage(socket: PtWebSocket, data: unknown): Promise<void> {
  const req = getReqObject(data)
  if (!req || !checkReqObject(req)) {
    socket.close(1008, "Invalid message")
    return
  }

  if (req.operateType !== "FIRST_SEND" && !isSocketBoundToRequest(socket, req)) {
    socket.close(4003, "Unauthorized socket binding")
    return
  }

  if (req.operateType === "FIRST_SEND") await handleFirstSend(socket, req)
  else if (req.operateType === "SET_PLAYER") await handleSetPlayer(socket, req as ReqOperatePlayer)
  else if (req.operateType === "SET_QUEUE_INDEX") await handleSetQueueIndex(socket, req as ReqSetQueueIndex)
  else if (req.operateType === "ADVANCE_QUEUE") await handleAdvanceQueue(socket, req as ReqAdvanceQueue)
  else if (req.operateType === "SET_PLAY_MODE") await handleSetPlayMode(socket, req as ReqSetPlayMode)
  else if (req.operateType === "APPEND_QUEUE") await handleAppendQueue(socket, req as ReqAppendQueue)
  else if (req.operateType === "IMPORT_PLAYLIST") await handleImportPlaylist(socket, req as ReqImportPlaylist)
  else if (req.operateType === "QUEUE_REMOVE_ITEM") await handleQueueRemoveItem(socket, req as ReqQueueRemoveItem)
  else if (req.operateType === "QUEUE_SKIP_CURRENT") await handleQueueSkipCurrent(socket, req as ReqQueueSkipCurrent)
  else if (req.operateType === "QUEUE_PLAY_NEXT") await handleQueuePlayNext(socket, req as ReqQueuePlayNext)
  else if (req.operateType === "CHAT_SEND") await handleChatSend(socket, req as ReqChatSend)
  else if (req.operateType === "HEARTBEAT") handleHeartbeat(socket, req)
}

function isSocketBoundToRequest(socket: PtWebSocket, req: ReqBase): boolean {
  return Boolean(
    socket.roomId
    && socket.clientId
    && socket.roomId === req.roomId
    && socket.clientId === req["x-pt-local-id"]
  )
}

function handleHeartbeat(socket: PtWebSocket, req: ReqBase): void {
  if (!isSocketBoundToRequest(socket, req)) {
    socket.close(4003, "Unauthorized heartbeat")
    return
  }
  broadcaster.send(socket, { responseType: "HEARTBEAT" })
}

async function handleFirstSend(socket: PtWebSocket, req: ReqBase): Promise<void> {
  const clientId = req["x-pt-local-id"]
  if (socket.roomId && (socket.roomId !== req.roomId || socket.clientId !== clientId)) {
    socket.close(4003, "Socket already bound to another room or identity")
    return
  }

  const room = await roomRepo.get(req.roomId)
  const guestId = getOperatorGuestId(clientId, room)
  if (!room || room.oState !== "OK" || !guestId) {
    socket.close(4003, "Not a room member")
    return
  }

  const roomCfg = normalizeRoomConfig(room.config || defaultRoomCfg)
  const queue = normalizeQueue(room.queue)
  socket.clientId = clientId
  socket.guestId = guestId
  broadcaster.joinRoom(socket, req.roomId)

  broadcaster.send(socket, {
    responseType: "NEW_STATUS",
    roomStatus: {
      roomId: req.roomId,
      roomName: room.roomName,
      content: room.content,
      playStatus: room.playStatus,
      speedRate: room.speedRate,
      operator: room.operator,
      contentStamp: room.contentStamp,
      operateStamp: room.operateStamp,
      playEpoch: getRoomPlayEpoch(req.roomId),
      everyoneCanOperatePlayer: roomCfg.everyoneCanOperatePlayer,
      permissions: roomCfg.permissions,
      queue,
      currentIndex: queue?.currentIndex,
      currentItemId: queue?.currentItemId,
      playMode: queue?.playMode
    }
  })
  broadcaster.send(socket, {
    responseType: "CHAT_HISTORY",
    chatMessages: getChatHistory(req.roomId)
  })
  broadcaster.send(socket, {
    responseType: "ROOM_NOTICE_HISTORY",
    roomNotices: getRoomNoticeHistory(req.roomId)
  })
  const progress = getPlaylistImportProgress(req.roomId)
  if (progress) {
    broadcaster.send(socket, {
      responseType: "PLAYLIST_IMPORT_PROGRESS",
      playlistImportProgress: progress
    })
  }
}

async function handleSetPlayer(socket: PtWebSocket, req: ReqOperatePlayer): Promise<void> {
  if (!Number.isFinite(req.contentStamp) || req.contentStamp < 0) {
    sendOperationError(socket, req, "播放进度不能为负数")
    return
  }

  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return
    }

    const clientId = req["x-pt-local-id"]
    const guestId = getOperatorGuestId(clientId, room)
    if (!guestId) {
      socket.close(4003, "Not a room member")
      return
    }

    const isOwner = room.owner === clientId
    if (!canOperatePlayer(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return
    }

    const currentEpoch = getRoomPlayEpoch(req.roomId)
    if (typeof req.playEpoch === "number" && req.playEpoch !== currentEpoch) return
    const currentItemId = normalizeQueue(room.queue)?.currentItemId
    if (typeof req.itemId === "string" && req.itemId.trim() && currentItemId && req.itemId !== currentItemId) {
      return
    }

    const now = Date.now()
    if (shouldIgnoreStalePauseAfterQueueSwitch(req.roomId, guestId, req.playStatus)) return
    if (shouldIgnoreRapidSameOperator(room, guestId, now, req["x-pt-stamp"])) return

    const { patch, roomStatus } = buildPlaybackUpdate({
      room,
      roomId: req.roomId,
      req,
      guestId,
      isOwner,
      defaultRoomCfg,
      serverNow: now,
      playEpoch: currentEpoch
    })
    await roomRepo.update(req.roomId, patch)
    broadcaster.broadcastRoomStatus(req.roomId, roomStatus)
  })
}

async function handleSetQueueIndex(socket: PtWebSocket, req: ReqSetQueueIndex): Promise<void> {
  const precheck = await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return null
    }
    const clientId = req["x-pt-local-id"]
    if (!getOperatorGuestId(clientId, room)) {
      socket.close(4003, "Not a room member")
      return null
    }
    if (!canControlPlayback(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return null
    }
    const queue = normalizeQueue(room.queue)
    if (!queue || req.index < 0 || req.index >= queue.items.length) return null
    return { targetItem: queue.items[req.index] }
  })
  if (!precheck) return

  const resolved = await resolveTargetItemOutsideLock(req.roomId, precheck.targetItem)
  if (!resolved) return

  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") return
    const queue = normalizeQueue(room.queue)
    if (!queue || !canControlPlayback(room, req["x-pt-local-id"], defaultRoomCfg)) return
    const targetIdx = queue.items.findIndex(item => item.id === precheck.targetItem.id)
    const idx = targetIdx >= 0 ? targetIdx : req.index
    if (idx < 0 || idx >= queue.items.length) return
    await commitQueueSwitchLocked(req.roomId, { ...room, queue }, idx, req["x-pt-local-id"], "PLAYING", resolved)
  })
}

async function handleAdvanceQueue(socket: PtWebSocket, req: ReqAdvanceQueue): Promise<void> {
  const decision = await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return null
    }
    const clientId = req["x-pt-local-id"]
    const guestId = getOperatorGuestId(clientId, room)
    if (!guestId) {
      socket.close(4003, "Not a room member")
      return null
    }
    if (!canControlPlayback(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return null
    }
    const queue = normalizeQueue(room.queue)
    if (!queue || queue.items.length < 1) return null

    const isAuto = req.direction === "auto"
    if (isAuto && room.playStatus !== "PLAYING") return null
    if (req.fromIndex !== queue.currentIndex) return null
    if (typeof req.fromItemId === "string" && req.fromItemId.trim() && queue.currentItemId && req.fromItemId !== queue.currentItemId) {
      return null
    }
    const currentEpoch = getRoomPlayEpoch(req.roomId)
    if (typeof req.playEpoch === "number") {
      if (req.playEpoch !== currentEpoch) return null
    } else if (isAuto) {
      const now = Date.now()
      const lastAuto = lastAutoAdvanceStamps.get(req.roomId) || 0
      if (now - lastAuto < MIN_LEGACY_AUTO_ADVANCE_MS) return null
      lastAutoAdvanceStamps.set(req.roomId, now)
    }

    const nextIndex = getNextQueueIndex(queue, req.direction)
    if (nextIndex < 0) {
      await pauseQueueAtEndLocked(req.roomId, { ...room, queue }, guestId, "队列播放结束")
      return null
    }

    return {
      expectedEpoch: currentEpoch,
      fromItemId: queue.currentItemId,
      targetIndex: nextIndex,
      targetItem: queue.items[nextIndex]
    }
  })

  if (!decision) return

  const resolved = await resolveTargetItemOutsideLock(req.roomId, decision.targetItem)
  if (!resolved) return

  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") return
    if (getRoomPlayEpoch(req.roomId) !== decision.expectedEpoch) return
    const queue = normalizeQueue(room.queue)
    if (!queue || !canControlPlayback(room, req["x-pt-local-id"], defaultRoomCfg)) return
    if (decision.fromItemId && queue.currentItemId !== decision.fromItemId) return
    const targetIdx = queue.items.findIndex(item => item.id === decision.targetItem.id)
    const idx = targetIdx >= 0 ? targetIdx : decision.targetIndex
    if (idx < 0 || idx >= queue.items.length) return
    await commitQueueSwitchLocked(req.roomId, { ...room, queue }, idx, req["x-pt-local-id"], "PLAYING", resolved)
  })
}

async function handleSetPlayMode(socket: PtWebSocket, req: ReqSetPlayMode): Promise<void> {
  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return
    }
    const clientId = req["x-pt-local-id"]
    const guestId = getOperatorGuestId(clientId, room)
    if (!guestId) {
      socket.close(4003, "Not a room member")
      return
    }
    const baseQueue = normalizeQueue(room.queue)
    if (!baseQueue) return
    if (!canControlPlayback(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return
    }
    if (!isPlayMode(req.playMode)) return

    const queue = normalizeQueue({ ...baseQueue, playMode: req.playMode }) as RoomQueue
    await roomRepo.update(req.roomId, { queue, operator: guestId })
    broadcaster.broadcastRoomStatus(
      req.roomId,
      buildQueueRoomStatus(req.roomId, room, queue, guestId, getRoomPlayEpoch(req.roomId))
    )
    broadcastRoomNotice(req.roomId, "playback", `播放方式切换为${playModeLabel(queue.playMode)}`)
  })
}

async function handleAppendQueue(socket: PtWebSocket, req: ReqAppendQueue): Promise<void> {
  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return
    }
    const clientId = req["x-pt-local-id"]
    const guestId = getOperatorGuestId(clientId, room)
    if (!guestId) {
      socket.close(4003, "Not a room member")
      return
    }
    // Least privilege: APPEND_QUEUE requires queue management permission (playlist import uses IMPORT_PLAYLIST)
    if (!canOperateQueue(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return
    }

    const incoming = sanitizeQueueItems(req.items)
    if (!incoming.length) return

    const existingQueue = normalizeQueue(room.queue)
    const wasEmptyQueue = Boolean(existingQueue && existingQueue.items.length === 0)
    const baseQueue: RoomQueue = existingQueue
      || { items: room.content?.audioUrl ? [contentToQueueItem(room.content)] : [], currentIndex: 0, playMode: "sequence" }
    const queue = reconcileQueueCurrent(baseQueue, { ...baseQueue, items: [...baseQueue.items, ...incoming] })

    if (wasEmptyQueue && queue.items.length > 0) {
      const first = queue.items[queue.currentIndex]
      const nextContent: ContentData = {
        infoType: "podcast",
        audioUrl: first.audioUrl || "",
        sourceType: first.sourceType,
        title: first.title,
        imageUrl: first.imageUrl || "",
        linkUrl: first.linkUrl || "",
        seriesName: first.artist || ""
      }
      const now = Date.now()
      const nextEpoch = bumpRoomPlayEpoch(req.roomId)
      const updatedRoom: Room = {
        ...room,
        content: nextContent,
        queue,
        playStatus: "PAUSED",
        contentStamp: 0,
        operateStamp: now,
        operator: guestId
      }
      await roomRepo.update(req.roomId, {
        content: nextContent,
        queue,
        playStatus: "PAUSED",
        contentStamp: 0,
        operateStamp: now,
        operator: guestId
      })
      broadcaster.broadcastRoomStatus(req.roomId, buildQueueRoomStatus(req.roomId, updatedRoom, queue, guestId, nextEpoch))
      broadcastRoomNotice(req.roomId, "queue", `添加了 ${incoming.length} 首歌曲到队列`)
      return
    }

    await roomRepo.update(req.roomId, { queue, operator: guestId })
    broadcaster.broadcastRoomStatus(
      req.roomId,
      buildQueueRoomStatus(req.roomId, room, queue, guestId, getRoomPlayEpoch(req.roomId))
    )
    broadcastRoomNotice(req.roomId, "queue", `添加了 ${incoming.length} 首歌曲到队列`)
  })
}

async function handleImportPlaylist(socket: PtWebSocket, req: ReqImportPlaylist): Promise<void> {
  const clientId = req["x-pt-local-id"]
  const room = await roomRepo.get(req.roomId)
  if (!room || room.oState !== "OK") {
    socket.close(4004, "Room unavailable")
    return
  }
  if (!getOperatorGuestId(clientId, room)) {
    socket.close(4003, "Not a room member")
    return
  }
  if (!canImportPlaylist(room, clientId, defaultRoomCfg)) {
    sendOperationError(socket, req)
    return
  }
  const cleanLink = extractFirstHttpUrl(req.link || "")
  if (!cleanLink) {
    sendOperationError(socket, req, "请提供有效的歌单链接")
    return
  }

  const progress = await importPlaylistByLink(req.roomId, cleanLink, clientId)
  broadcaster.send(socket, {
    responseType: "PLAYLIST_IMPORT_PROGRESS",
    playlistImportProgress: progress
  })
  if (progress.status === "failed") {
    broadcastRoomNotice(req.roomId, "playlist_import", progress.message || "歌单导入失败")
  }
}

async function handleQueueRemoveItem(socket: PtWebSocket, req: ReqQueueRemoveItem): Promise<void> {
  const decision = await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return null
    }
    const clientId = req["x-pt-local-id"]
    const guestId = getOperatorGuestId(clientId, room)
    if (!guestId) {
      socket.close(4003, "Not a room member")
      return null
    }
    const baseQueue = normalizeQueue(room.queue)
    if (!baseQueue) return null
    if (!canOperateQueue(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return null
    }

    const result = removeQueueItem(baseQueue, req.itemId)
    if (!result) return null
    const removedItem = baseQueue.items.find(item => item.id === req.itemId)

    if (!result.queue.items.length) {
      const now = Date.now()
      const nextEpoch = bumpRoomPlayEpoch(req.roomId)
      const emptyContent: ContentData = {
        infoType: "podcast",
        audioUrl: "",
        sourceType: "audio",
        title: "",
        imageUrl: "",
        linkUrl: "",
        seriesName: ""
      }
      await roomRepo.update(req.roomId, {
        content: emptyContent,
        queue: result.queue,
        playStatus: "PAUSED",
        contentStamp: 0,
        operateStamp: now,
        operator: guestId
      })
      broadcaster.broadcastRoomStatus(req.roomId, {
        roomId: req.roomId,
        content: emptyContent,
        playStatus: "PAUSED",
        speedRate: room.speedRate,
        contentStamp: 0,
        operateStamp: now,
        playEpoch: nextEpoch,
        operator: guestId,
        queue: result.queue,
        currentIndex: result.queue.currentIndex,
        currentItemId: result.queue.currentItemId,
        playMode: result.queue.playMode
      })
      broadcastRoomNotice(req.roomId, "queue", `删除歌曲：${removedItem?.title || "未知歌曲"}`)
      return null
    }

    if (!result.removedCurrent) {
      await roomRepo.update(req.roomId, {
        queue: result.queue,
        operator: guestId
      })
      broadcaster.broadcastRoomStatus(
        req.roomId,
        buildQueueRoomStatus(req.roomId, room, result.queue, guestId, getRoomPlayEpoch(req.roomId))
      )
      broadcastRoomNotice(req.roomId, "queue", `删除歌曲：${removedItem?.title || "未知歌曲"}`)
      return null
    }

    return {
      targetItem: result.queue.items[result.queue.currentIndex],
      removedTitle: removedItem?.title || "未知歌曲",
      playStatus: room.playStatus
    }
  })

  if (!decision) return

  const resolved = await resolveTargetItemOutsideLock(req.roomId, decision.targetItem)
  if (!resolved) return

  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") return
    const baseQueue = normalizeQueue(room.queue)
    if (!baseQueue || !canOperateQueue(room, req["x-pt-local-id"], defaultRoomCfg)) return
    const result = removeQueueItem(baseQueue, req.itemId)
    if (!result || !result.queue.items.length) return
    const idx = result.queue.items.findIndex(item => item.id === decision.targetItem.id)
    const switchIdx = idx >= 0 ? idx : result.queue.currentIndex
    await commitQueueSwitchLocked(
      req.roomId,
      { ...room, queue: result.queue },
      switchIdx,
      req["x-pt-local-id"],
      room.playStatus,
      resolved,
      `删除当前歌曲：${decision.removedTitle}`
    )
  })
}

async function handleQueueSkipCurrent(socket: PtWebSocket, req: ReqQueueSkipCurrent): Promise<void> {
  const decision = await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return null
    }
    const clientId = req["x-pt-local-id"]
    const guestId = getOperatorGuestId(clientId, room)
    if (!guestId) {
      socket.close(4003, "Not a room member")
      return null
    }
    const queue = normalizeQueue(room.queue)
    if (!queue) return null
    if (!canOperateQueue(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return null
    }

    const skippedTitle = getCurrentQueueItemTitle(queue)
    const nextIndex = getSkipQueueIndex(queue)
    if (nextIndex < 0) {
      await pauseQueueAtEndLocked(req.roomId, { ...room, queue }, guestId, "已跳过当前歌曲，队列暂无可播放歌曲")
      return null
    }

    return {
      expectedEpoch: getRoomPlayEpoch(req.roomId),
      targetIndex: nextIndex,
      targetItem: queue.items[nextIndex],
      skippedTitle
    }
  })

  if (!decision) return

  const resolved = await resolveTargetItemOutsideLock(req.roomId, decision.targetItem)
  if (!resolved) return

  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") return
    if (getRoomPlayEpoch(req.roomId) !== decision.expectedEpoch) return
    const queue = normalizeQueue(room.queue)
    if (!queue || !canOperateQueue(room, req["x-pt-local-id"], defaultRoomCfg)) return
    const targetIdx = queue.items.findIndex(item => item.id === decision.targetItem.id)
    const idx = targetIdx >= 0 ? targetIdx : decision.targetIndex
    if (idx < 0 || idx >= queue.items.length) return
    await commitQueueSwitchLocked(
      req.roomId,
      { ...room, queue },
      idx,
      req["x-pt-local-id"],
      room.playStatus,
      resolved,
      `已跳过当前歌曲：${decision.skippedTitle}`
    )
  })
}

async function handleQueuePlayNext(socket: PtWebSocket, req: ReqQueuePlayNext): Promise<void> {
  await withRoomLock(req.roomId, async () => {
    const room = await roomRepo.get(req.roomId)
    if (!room || room.oState !== "OK") {
      socket.close(4004, "Room unavailable")
      return
    }
    const clientId = req["x-pt-local-id"]
    const guestId = getOperatorGuestId(clientId, room)
    if (!guestId) {
      socket.close(4003, "Not a room member")
      return
    }
    const baseQueue = normalizeQueue(room.queue)
    if (!baseQueue) return
    if (!canOperateQueue(room, clientId, defaultRoomCfg)) {
      sendOperationError(socket, req)
      return
    }

    const queue = moveQueueItemAfterCurrent(baseQueue, req.itemId)
    if (!queue) return
    const targetItem = baseQueue.items.find(item => item.id === req.itemId)

    await roomRepo.update(req.roomId, {
      queue,
      operator: guestId
    })
    broadcaster.broadcastRoomStatus(
      req.roomId,
      buildQueueRoomStatus(req.roomId, room, queue, guestId, getRoomPlayEpoch(req.roomId))
    )
    broadcastRoomNotice(req.roomId, "queue", `设为下一首：${targetItem?.title || "未知歌曲"}`)
  })
}

async function handleChatSend(socket: PtWebSocket, req: ReqChatSend): Promise<void> {
  const room = await roomRepo.get(req.roomId)
  const participant = getRoomParticipant(req["x-pt-local-id"], room)
  if (!room || room.oState !== "OK" || !participant) {
    socket.close(4003, "Not a room member")
    return
  }

  const contentResult = normalizeChatContent(req.content)
  if (!contentResult.ok || !contentResult.content) {
    sendOperationError(socket, req, contentResult.message || "消息发送失败")
    return
  }

  const rateLimit = checkChatRateLimit(req.roomId, participant.guestId)
  if (!rateLimit.allowed) {
    sendOperationError(socket, req, "发送太快了，请稍后再发")
    return
  }

  const chatMessage = appendChatMessage({
    roomId: req.roomId,
    senderId: participant.guestId,
    senderName: participant.nickName,
    content: contentResult.content
  })
  broadcaster.broadcastToRoom(req.roomId, {
    responseType: "CHAT_MESSAGE",
    chatMessage
  })
}

async function pauseQueueAtEndLocked(
  roomId: string,
  room: Room,
  guestId: string,
  noticeContent = "队列播放结束"
): Promise<void> {
  const now = Date.now()
  const nextEpoch = bumpRoomPlayEpoch(roomId)
  await roomRepo.update(roomId, {
    playStatus: "PAUSED",
    contentStamp: 0,
    operateStamp: now,
    operator: guestId,
    queue: room.queue
  })
  broadcaster.broadcastRoomStatus(roomId, {
    roomId,
    playStatus: "PAUSED",
    speedRate: room.speedRate,
    contentStamp: 0,
    operateStamp: now,
    playEpoch: nextEpoch,
    operator: guestId,
    queue: room.queue,
    currentIndex: room.queue?.currentIndex,
    currentItemId: room.queue?.currentItemId,
    playMode: room.queue?.playMode
  })
  broadcastRoomNotice(roomId, "playback", noticeContent)
}

async function resolveTargetItemOutsideLock(roomId: string, targetItem: QueueItem): Promise<ContentData | null> {
  if (!targetItem.audioUrl && !canLazyResolveQueueItem(roomId, targetItem)) return null
  const content = await resolveQueueItemContent(targetItem)
  if (!content?.audioUrl) {
    rememberLazyResolveFailure(targetItem)
    return null
  }
  return content
}

async function commitQueueSwitchLocked(
  roomId: string,
  room: Room,
  index: number,
  clientId: string,
  nextPlayStatus: "PLAYING" | "PAUSED",
  content: ContentData,
  noticeContent?: string
): Promise<void> {
  const baseQueue = normalizeQueue(room.queue)
  if (!baseQueue || index < 0 || index >= baseQueue.items.length) return
  const guestId = getOperatorGuestId(clientId, room)
  if (!guestId) return

  const targetItem = baseQueue.items[index]
  const queue: RoomQueue = {
    ...baseQueue,
    currentIndex: index,
    currentItemId: targetItem.id,
    items: baseQueue.items.map((item, idx) => idx === index ? { ...item, audioUrl: content.audioUrl } : item)
  }
  const cleanContent: ContentData = { ...content }
  delete cleanContent.queue
  delete cleanContent.pendingPlaylistImport
  rememberQueueSwitchPauseGuard(roomId, guestId)

  const now = Date.now()
  const nextEpoch = bumpRoomPlayEpoch(roomId)
  await roomRepo.update(roomId, {
    content: cleanContent,
    queue,
    playStatus: nextPlayStatus,
    contentStamp: 0,
    operateStamp: now,
    operator: guestId
  })
  broadcaster.broadcastRoomStatus(roomId, {
    roomId,
    content: cleanContent,
    playStatus: nextPlayStatus,
    speedRate: room.speedRate,
    contentStamp: 0,
    operateStamp: now,
    playEpoch: nextEpoch,
    operator: guestId,
    queue,
    currentIndex: queue.currentIndex,
    currentItemId: queue.currentItemId,
    playMode: queue.playMode
  })
  broadcastRoomNotice(roomId, "playback", noticeContent || `切换歌曲：${targetItem.title || "未知歌曲"}`)
}

function getCurrentQueueItemTitle(queue: RoomQueue): string {
  const currentItem = queue.currentItemId
    ? queue.items.find(item => item.id === queue.currentItemId)
    : queue.items[queue.currentIndex]
  return currentItem?.title || "未知歌曲"
}

function canLazyResolveQueueItem(roomId: string, item: QueueItem): boolean {
  const now = Date.now()
  const itemKey = queueItemResolveKey(item)
  const failedAt = lazyResolveFailCache.get(itemKey)
  if (failedAt && now - failedAt < LAZY_RESOLVE_FAIL_COOLDOWN_MS) return false
  if (failedAt) lazyResolveFailCache.delete(itemKey)

  const lastRoomResolve = lazyResolveRoomStamps.get(roomId) || 0
  if (now - lastRoomResolve < LAZY_RESOLVE_ROOM_INTERVAL_MS) return false
  lazyResolveRoomStamps.set(roomId, now)
  return true
}

function rememberLazyResolveFailure(item: QueueItem): void {
  lazyResolveFailCache.set(queueItemResolveKey(item), Date.now())
}

function queueItemResolveKey(item: QueueItem): string {
  return `${item.sourceType}:${item.resourceId || item.linkUrl || item.id}`
}

function checkReqObject(data: ReqBase | ReqOperatePlayer | ReqSetQueueIndex | ReqAdvanceQueue | ReqSetPlayMode | ReqAppendQueue | ReqImportPlaylist | ReqQueueRemoveItem | ReqQueueSkipCurrent | ReqQueuePlayNext | ReqChatSend): boolean {
  if (!data) return false
  if (!data.operateType || !data.roomId || !data["x-pt-local-id"] || !data["x-pt-stamp"]) return false
  if (!["FIRST_SEND", "SET_PLAYER", "HEARTBEAT", "SET_QUEUE_INDEX", "ADVANCE_QUEUE", "SET_PLAY_MODE", "APPEND_QUEUE", "IMPORT_PLAYLIST", "QUEUE_REMOVE_ITEM", "QUEUE_SKIP_CURRENT", "QUEUE_PLAY_NEXT", "CHAT_SEND"].includes(data.operateType)) return false

  if (data.operateType === "SET_PLAYER") {
    const req = data as ReqOperatePlayer
    if (!req.playStatus || !req.speedRate) return false
    if (!["PLAYING", "PAUSED"].includes(req.playStatus)) return false
    if (!isSpeedRate(req.speedRate)) return false
    if (typeof req.contentStamp !== "number" || !Number.isFinite(req.contentStamp)) return false
  }

  if (data.operateType === "SET_QUEUE_INDEX") {
    const req = data as ReqSetQueueIndex
    if (!Number.isInteger(req.index)) return false
  }

  if (data.operateType === "ADVANCE_QUEUE") {
    const req = data as ReqAdvanceQueue
    if (!["next", "prev", "auto"].includes(req.direction)) return false
    if (!Number.isInteger(req.fromIndex)) return false
  }

  if (data.operateType === "SET_PLAY_MODE") {
    const req = data as ReqSetPlayMode
    if (!isPlayMode(req.playMode)) return false
  }

  if (data.operateType === "APPEND_QUEUE") {
    const req = data as ReqAppendQueue
    if (!Array.isArray(req.items) || req.items.length < 1) return false
  }

  if (data.operateType === "IMPORT_PLAYLIST") {
    const req = data as ReqImportPlaylist
    if (typeof req.link !== "string" || !extractFirstHttpUrl(req.link)) return false
  }

  if (data.operateType === "QUEUE_REMOVE_ITEM" || data.operateType === "QUEUE_PLAY_NEXT") {
    const req = data as ReqQueueRemoveItem | ReqQueuePlayNext
    if (typeof req.itemId !== "string" || !req.itemId.trim()) return false
  }

  if (data.operateType === "CHAT_SEND") {
    const req = data as ReqChatSend
    if (typeof req.content !== "string") return false
  }

  return true
}

function getReqObject(data: unknown): ReqBase | undefined {
  try {
    const tmpStr = Buffer.isBuffer(data) ? data.toString() : String(data || "")
    if (!tmpStr) return undefined
    return JSON.parse(tmpStr) as ReqBase
  } catch (err) {
    console.error("parse websocket message failed", err)
    return undefined
  }
}

function getOperatorGuestId(clientId: string, room?: Room): string | undefined {
  return getRoomParticipant(clientId, room)?.guestId
}

function getRoomParticipant(clientId: string, room?: Room): Participant | undefined {
  if (!room) return undefined
  if (room.oState === "EXPIRED" || room.oState === "DELETED") return undefined
  return room.participants.find(v => v.nonce === clientId)
}

function isSpeedRate(value: string): value is SpeedRate {
  return ["0.8", "1", "1.2", "1.5", "1.7"].includes(value)
}

function broadcastRoomNotice(roomId: string, type: RoomNoticeType, content: string): void {
  const text = content.trim()
  if (!text) return
  const notice = appendRoomNotice({ roomId, type, content: text })
  broadcaster.broadcastRoomNotice(roomId, notice)
}

function playModeLabel(playMode: string): string {
  if (playMode === "shuffle") return "随机"
  if (playMode === "single") return "单曲循环"
  return "顺序"
}

function sendOperationError(socket: PtWebSocket, req: ReqBase, message?: string): void {
  broadcaster.send(socket, {
    responseType: "OPERATION_ERROR",
    operationError: {
      roomId: req.roomId,
      operateType: req.operateType,
      message: message || getPermissionDeniedMessage(req.operateType)
    }
  })
}

function getPermissionDeniedMessage(operateType: string): string {
  if (operateType === "IMPORT_PLAYLIST") return "房主已关闭普通成员导入歌单权限"
  if (operateType === "QUEUE_REMOVE_ITEM" || operateType === "QUEUE_SKIP_CURRENT" || operateType === "QUEUE_PLAY_NEXT") {
    return "房主已关闭普通成员管理队列权限"
  }
  if (operateType === "APPEND_QUEUE") return "房主已关闭普通成员管理队列权限"
  return "房主已关闭普通成员播放控制权限"
}

function rememberQueueSwitchPauseGuard(roomId: string, guestId: string): void {
  queueSwitchPauseGuards.set(roomId, {
    guestId,
    until: Date.now() + STALE_PAUSE_AFTER_QUEUE_SWITCH_MS
  })
}

function shouldIgnoreStalePauseAfterQueueSwitch(roomId: string, guestId: string, playStatus: string): boolean {
  if (playStatus !== "PAUSED") return false
  const guard = queueSwitchPauseGuards.get(roomId)
  if (!guard) return false
  if (Date.now() > guard.until) {
    queueSwitchPauseGuards.delete(roomId)
    return false
  }
  return guard.guestId === guestId
}
