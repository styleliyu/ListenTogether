import { RefObject, useCallback, useEffect, useMemo, useRef } from "react"
import { useNavigate, useParams } from "react-router-dom"
import { useRoomStore } from "../stores/roomStore"
import { useHeartbeat } from "./useHeartbeat"
import { useRoomWebSocket } from "./useRoomWebSocket"
import { useRoomPermissions } from "./useRoomPermissions"
import {
  getReSeek,
  isSamePlayingTrack,
  isSameQueueItems,
  useAudioPlayer,
} from "./useAudioPlayer"
import {
  buildPlaybackSignature,
  contentToQueueItems,
  enterResToErrState,
  type RoomStatusClassification,
} from "./roomPageHelpers"
import { createFollowSyncGuard } from "./followSyncGuard"
import {
  createWsReconnectController,
  DEFAULT_SNAPSHOT_TIMEOUT_MS,
} from "./wsReconnectPolicy"
import ptUtil from "../utils/pt-util"
import time from "../utils/time"
import util from "../utils/util"
import {
  requestCancelPlaylistImport,
  requestDeleteRoom,
  requestEnter,
  requestHeartbeat,
  requestLeave,
  requestParse,
  requestSetRoomName,
  requestSetRoomPermissions,
  requestTransferOwner,
} from "../services/roomRequest"
import { ensureServerToken } from "../services/session"
import {
  extractControlledRecordingId,
  extractDirectAudioUrl,
  hasPlayableTrackReference,
  resolvePersonalPlaybackSource,
  verifyPersonalPlaybackAccess,
  type ResolvedPlaybackSource,
} from "../services/playback"
import { handleShowMoreBox, showParticipants } from "../utils/format"
import type {
  PageData,
  PlayMode,
  QueueItem,
  RevokeType,
  RoomStatus,
  WsMsgRes,
} from "../types"

const COLLECT_TIMEOUT = 300
const MAX_HB_NUM = 960
const PAUSED_IDLE_LEAVE_TIMEOUT_SEC = 30 * 60
const STALE_PLAYBACK_REPORT_SUPPRESS_MS = 2500
const PENDING_REMOTE_CONFIRM_MS = 2500

function getCurrentQueueItem(data: PageData): QueueItem | undefined {
  const queue = data.queue
  if (!queue) return undefined
  if (queue.currentItemId) {
    const byId = queue.items.find(item => item.id === queue.currentItemId)
    if (byId) return byId
  }
  return queue.items[queue.currentIndex]
}

export function useRoomPage(playerEl: RefObject<HTMLElement>) {
  const { roomId = "" } = useParams()
  const navigate = useNavigate()
  const pageData = useRoomStore(state => state.pageData)
  const store = useRoomStore
  const heartbeat = useHeartbeat()
  const websocket = useRoomWebSocket()
  const audio = useAudioPlayer(playerEl)

  const nickNameRef = useRef("")
  const localIdRef = useRef("")
  const guestIdRef = useRef("")
  const memberGenerationRef = useRef<number>(0)
  const playEpochRef = useRef<number>(1)
  const playbackResolveTokenRef = useRef<number>(0)
  const playbackAbortRef = useRef<AbortController | null>(null)
  const accessCheckTokenRef = useRef<number>(0)
  const accessCheckAbortRef = useRef<AbortController | null>(null)
  const latestStatusRef = useRef<RoomStatus | null>(null)
  const timeoutCollectRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const heartbeatNumRef = useRef(0)
  const pausedSecRef = useRef(0)
  const hasAppliedInitialPlaybackStatusRef = useRef(false)
  const lastAppliedPlaybackSignatureRef = useRef("")
  const lastOperateLocalStampRef = useRef(0)
  const lastNewStatusFromWsStampRef = useRef(0)
  const lastHeartbeatStampRef = useRef(0)
  const suppressLocalPlaybackReportUntilRef = useRef(0)
  const queueActionLockUntilRef = useRef(0)
  const playlistImportPanelTouchedRef = useRef(false)
  const pendingPlayModeRef = useRef<{ value: PlayMode; until: number } | null>(null)
  const pendingPlaybackRateRef = useRef<{ value: number; until: number } | null>(null)
  const followGuardRef = useRef(createFollowSyncGuard())
  const wsReconnectRef = useRef<ReturnType<typeof createWsReconnectController> | null>(null)
  if (!wsReconnectRef.current) {
    wsReconnectRef.current = createWsReconnectController({
      onStatusChange: (status) => {
        store.getState().patchPageData({
          wsReconnectMessage: status.message,
          wsManualRetryRequired: status.state === "manual_retry",
        })
      },
    })
  }

  const getPageData = useCallback(() => store.getState().pageData, [store])
  const {
    canControlPlayback,
    canManageQueue,
    canImportPlaylist,
    showOperateFailed,
  } = useRoomPermissions(getPageData)

  const nextWsReqId = useCallback((prefix: string): string => {
    if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
      return `${prefix}_${crypto.randomUUID()}`
    }
    return `${prefix}_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`
  }, [])

  const sendWs = useCallback((obj: Record<string, any>): boolean => {
    return websocket.send({
      roomId: store.getState().pageData.roomId,
      "x-pt-local-id": localIdRef.current,
      "x-pt-stamp": time.getTime(),
      ...obj,
    })
  }, [store, websocket])

  const canSendQueueAction = useCallback((): boolean => {
    const now = time.getLocalTime()
    if (queueActionLockUntilRef.current > now) return false
    queueActionLockUntilRef.current = now + 350
    return true
  }, [])

  const suppressLocalPlaybackReport = useCallback((ms = STALE_PLAYBACK_REPORT_SUPPRESS_MS) => {
    suppressLocalPlaybackReportUntilRef.current = Math.max(
      suppressLocalPlaybackReportUntilRef.current,
      time.getLocalTime() + ms,
    )
  }, [])

  const shouldSuppressLocalPlaybackReport = useCallback(() => {
    return time.getLocalTime() < suppressLocalPlaybackReportUntilRef.current
  }, [])

  const abortPendingAccessCheck = useCallback(() => {
    accessCheckTokenRef.current += 1
    if (accessCheckAbortRef.current) {
      accessCheckAbortRef.current.abort()
      accessCheckAbortRef.current = null
    }
  }, [])

  const abortPendingPlaybackResolve = useCallback(() => {
    abortPendingAccessCheck()
    playbackResolveTokenRef.current += 1
    if (playbackAbortRef.current) {
      playbackAbortRef.current.abort()
      playbackAbortRef.current = null
    }
  }, [abortPendingAccessCheck])

  const onPlaybackAuthLost = useCallback((reason = "当前曲目播放授权已失效，已暂停本机跟听") => {
    abortPendingPlaybackResolve()
    store.getState().patchPageData({
      followingPaused: true,
      followingPauseReason: reason,
    })
    followGuardRef.current.pauseForAuthLoss(reason, {
      cancelPendingReport: () => {
        if (timeoutCollectRef.current) {
          clearTimeout(timeoutCollectRef.current)
          timeoutCollectRef.current = null
        }
        suppressLocalPlaybackReport()
      },
      pauseLocalPlayer: () => {
        audio.playStatusRef.current = "PAUSED"
        audio.pauseByRemote()
        audio.destroyPlayer()
      },
    })
  }, [abortPendingPlaybackResolve, audio, store, suppressLocalPlaybackReport])

  const classifyRoomStatus = useCallback((status: RoomStatus): RoomStatusClassification => {
    const data = store.getState().pageData
    const nextContent = status.content || data.content
    const nextQueue = status.queue || data.queue
    const epochChanged = Boolean(
      typeof status.playEpoch === "number"
      && status.playEpoch > 0
      && status.playEpoch !== playEpochRef.current,
    )
    const trackChanged = !isSamePlayingTrack(data.content, data.queue, nextContent, nextQueue) || epochChanged
    const nextSignature = buildPlaybackSignature(status, nextContent, nextQueue)
    const playbackStatusChanged = !hasAppliedInitialPlaybackStatusRef.current
      || trackChanged
      || nextSignature !== lastAppliedPlaybackSignatureRef.current
    return { trackChanged, playbackStatusChanged }
  }, [store])

  const createPlayer = useCallback((preResolved?: ResolvedPlaybackSource) => {
    const data = store.getState().pageData
    const content = data.content
    const currentItem = getCurrentQueueItem(data)
    if (!content || !hasPlayableTrackReference(content, currentItem, data.queue)) {
      preResolved?.revoke()
      abortPendingPlaybackResolve()
      audio.playStatusRef.current = "PAUSED"
      audio.destroyPlayer()
      return
    }

    abortPendingPlaybackResolve()
    const resolveToken = ++playbackResolveTokenRef.current
    const readyToken = audio.preparePlayer()
    const boundEpoch = playEpochRef.current
    const boundItemId = data.queue?.currentItemId || currentItem?.id || ""
    const effectiveContent = currentItem
      ? {
          ...content,
          title: currentItem.title || content.title,
          imageUrl: currentItem.imageUrl || content.imageUrl,
          seriesName: currentItem.artist || content.seriesName,
          audioUrl: currentItem.audioUrl || "",
          recordingId: currentItem.recordingId || undefined,
        }
      : content

    const mountPlayer = (resolved: ResolvedPlaybackSource) => {
      if (resolveToken !== playbackResolveTokenRef.current) {
        resolved.revoke()
        audio.cancelLoading(readyToken)
        return
      }
      if (!resolved.ok || !resolved.src) {
        resolved.revoke()
        audio.cancelLoading(readyToken)
        if (!resolved.aborted && resolved.authLost) {
          onPlaybackAuthLost(resolved.reason || "当前曲目播放授权已失效，已暂停本机跟听")
        }
        return
      }

      audio.createPlayer(effectiveContent, {
        durationchange: () => undefined,
        pause: () => {
          if (boundEpoch !== playEpochRef.current) return
          audio.playStatusRef.current = "PAUSED"
          collectLatestStatus(boundEpoch, boundItemId)
        },
        playing: () => {
          if (boundEpoch !== playEpochRef.current) return
          pausedSecRef.current = 0
          audio.playStatusRef.current = "PLAYING"
          collectLatestStatus(boundEpoch, boundItemId)
        },
        ratechange: () => {
          if (boundEpoch !== playEpochRef.current) return
          pendingPlaybackRateRef.current = {
            value: Number(audio.localPlaybackRateRef.current || 1),
            until: time.getLocalTime() + PENDING_REMOTE_CONFIRM_MS,
          }
          collectLatestStatus(boundEpoch, boundItemId)
        },
        seeked: () => {
          if (boundEpoch !== playEpochRef.current) return
          collectLatestStatus(boundEpoch, boundItemId)
        },
        ended: () => {
          if (boundEpoch !== playEpochRef.current) return
          if (followGuardRef.current.shouldBlockLocalReport()) return
          if (!store.getState().pageData.queue) return
          suppressLocalPlaybackReport()
          sendAdvanceQueue("auto", boundEpoch, boundItemId)
        },
        prev: () => onQueueAdvance("prev"),
        next: () => onQueueAdvance("next"),
      }, (target) => {
        if (store.getState().pageData.amIOwner || !target) return true
        const restricted = ["play_or_pause", "forward", "backward", "speed", "seek"].includes(target)
        if (restricted && !canControlPlayback()) {
          showOperateFailed("房主已关闭普通成员播放控制权限。")
          return false
        }
        return true
      }, resolved.src, resolved.revoke, readyToken)
      audio.applyLocalPlaybackRate()
    }

    if (preResolved) {
      mountPlayer(preResolved)
      return
    }

    const controlledRecId = extractControlledRecordingId(content, currentItem, data.queue)
    if (!controlledRecId) {
      const directUrl = extractDirectAudioUrl(content, currentItem, data.queue)
      mountPlayer({
        ok: Boolean(directUrl),
        src: directUrl,
        controlled: false,
        revoke: () => undefined,
      })
      return
    }

    const abort = new AbortController()
    playbackAbortRef.current = abort
    void resolvePersonalPlaybackSource(content, currentItem, abort.signal, data.queue).then((resolved) => {
      if (playbackAbortRef.current === abort) playbackAbortRef.current = null
      mountPlayer(resolved)
    })
  }, [abortPendingPlaybackResolve, audio, canControlPlayback, onPlaybackAuthLost, showOperateFailed, store, suppressLocalPlaybackReport])

  const applyRoomStatus = useCallback((status: RoomStatus): RoomStatusClassification => {
    const classification = classifyRoomStatus(status)
    if (typeof status.playEpoch === "number" && status.playEpoch > 0) {
      playEpochRef.current = status.playEpoch
    }
    const current = store.getState().pageData
    const patch: Partial<typeof current> = {}
    if (status.content) {
      patch.content = status.content
      patch.showMoreBox = handleShowMoreBox(status.content)
    }
    if (status.queue) {
      const now = time.getLocalTime()
      const pendingPlayMode = pendingPlayModeRef.current
      const pendingConfirmed = Boolean(pendingPlayMode && status.queue.playMode === pendingPlayMode.value)
      const pendingExpired = Boolean(pendingPlayMode && pendingPlayMode.until <= now)
      if (pendingConfirmed || pendingExpired) {
        pendingPlayModeRef.current = null
        if (current.pendingPlayMode) patch.pendingPlayMode = undefined
      }
      if (!pendingPlayModeRef.current && current.pendingPlayMode && current.pendingPlayMode === status.queue.playMode) {
        patch.pendingPlayMode = undefined
      }
      if (!isSameQueueItems(current.queue, status.queue)) patch.queue = status.queue
    }
    if (typeof status.roomName === "string") patch.roomName = status.roomName
    if (Object.keys(patch).length > 0) store.getState().patchPageData(patch)
    if (status.everyoneCanOperatePlayer || status.permissions) {
      store.getState().applyPermissions(status.permissions, status.everyoneCanOperatePlayer)
    }

    if (classification.trackChanged) {
      suppressLocalPlaybackReport()
      audio.playStatusRef.current = "PAUSED"
      if (followGuardRef.current.shouldBlockLocalReport()) {
        abortPendingPlaybackResolve()
        audio.destroyPlayer()
      } else {
        createPlayer()
      }
    }
    return classification
  }, [abortPendingPlaybackResolve, audio, classifyRoomStatus, createPlayer, store, suppressLocalPlaybackReport])

  const applyRemotePlaybackRate = useCallback((speedRate: string) => {
    const remoteRate = Number(speedRate || 1)
    if (!Number.isFinite(remoteRate) || remoteRate <= 0) return

    const now = time.getLocalTime()
    const pending = pendingPlaybackRateRef.current
    if (pending) {
      if (Math.abs(remoteRate - pending.value) < 0.001 || pending.until <= now) {
        pendingPlaybackRateRef.current = null
      } else {
        audio.applyLocalPlaybackRate()
        return
      }
    }

    audio.setLocalPlaybackRate(remoteRate, true)
  }, [audio])

  const receiveNewStatus = useCallback(async (fromType: RevokeType = "ws") => {
    const latestStatus = latestStatusRef.current
    const data = store.getState().pageData
    if (!latestStatus || latestStatus.roomId !== data.roomId) return

    const remoteTrackKey = latestStatus.currentItemId
      || latestStatus.queue?.currentItemId
      || latestStatus.content?.recordingId
      || latestStatus.content?.audioUrl
      || ""
    followGuardRef.current.onRemoteTrackObserved(remoteTrackKey)

    const statusType = applyRoomStatus(latestStatus)
    if (followGuardRef.current.shouldBlockLocalReport()) return
    if (!statusType.trackChanged && !statusType.playbackStatusChanged) return

    const ready = await audio.waitReady()
    if (!ready || followGuardRef.current.shouldBlockLocalReport()) return
    if (latestStatusRef.current !== latestStatus) return

    hasAppliedInitialPlaybackStatusRef.current = true
    const player = audio.playerRef.current
    if (!player) return

    const reSeekSec = getReSeek(
      latestStatus,
      audio.srcDurationRef.current,
      player.currentTime || 0,
      fromType,
    )
    if (reSeekSec >= 0) audio.seekByRemote(reSeekSec)

    applyRemotePlaybackRate(latestStatus.speedRate)

    const diffToEnd = (audio.srcDurationRef.current * 1000) - latestStatus.contentStamp
    const shouldForcePlayAfterTrackChange = statusType.trackChanged && latestStatus.playStatus === "PLAYING"
    if (shouldForcePlayAfterTrackChange || latestStatus.playStatus !== audio.playStatusRef.current) {
      if (!statusType.trackChanged && latestStatus.playStatus === "PLAYING" && audio.srcDurationRef.current > 0 && diffToEnd < 1000) return
      if (latestStatus.playStatus === "PLAYING") {
        try {
          await Promise.resolve(audio.playByRemote())
        }
        catch (err) {
          console.log("播放失败.....")
          console.log(err)
        }
      }
      else {
        audio.pauseByRemote()
      }
    }

    lastAppliedPlaybackSignatureRef.current = buildPlaybackSignature(
      latestStatus,
      store.getState().pageData.content,
      store.getState().pageData.queue,
    )
  }, [applyRemotePlaybackRate, applyRoomStatus, audio, store])

  const handleWebSocketMessage = useCallback((msgRes: WsMsgRes) => {
    if (msgRes.responseType === "CONNECTED") {
      const capturedRoomId = store.getState().pageData.roomId
      const capturedWs = websocket.wsRef.current
      void ensureServerToken().then((sessionToken) => {
        if (websocket.wsRef.current !== capturedWs) return
        if (store.getState().pageData.roomId !== capturedRoomId) return
        sendWs({
          operateType: "FIRST_SEND",
          ...(sessionToken ? { sessionToken } : {}),
          ...(memberGenerationRef.current ? { memberGeneration: memberGenerationRef.current } : {}),
        })
      }).catch(() => undefined)
      return
    }
    if (msgRes.responseType === "NEW_STATUS" && msgRes.roomStatus) {
      if (msgRes.roomStatus.roomId === store.getState().pageData.roomId) {
        wsReconnectRef.current?.onSyncRecovered()
      }
      lastNewStatusFromWsStampRef.current = time.getLocalTime()
      latestStatusRef.current = msgRes.roomStatus
      void receiveNewStatus("ws")
      return
    }
    if (msgRes.responseType === "PLAYBACK_ACCESS_CHANGED" && msgRes.playbackAccessChanged) {
      const change = msgRes.playbackAccessChanged
      const data = store.getState().pageData
      if (!change.recordingId || change.roomId !== data.roomId) return
      if (followGuardRef.current.shouldBlockLocalReport()) return
      const currentItem = getCurrentQueueItem(data)
      const currentRecId = extractControlledRecordingId(data.content, currentItem, data.queue)
      if (!currentRecId || currentRecId !== change.recordingId) return
      if (typeof change.playEpoch === "number" && change.playEpoch > 0 && change.playEpoch !== playEpochRef.current) {
        return
      }
      const capturedRoomId = data.roomId
      const capturedEpoch = playEpochRef.current
      const capturedRecId = currentRecId
      abortPendingAccessCheck()
      const abort = new AbortController()
      accessCheckAbortRef.current = abort
      const checkToken = ++accessCheckTokenRef.current
      void verifyPersonalPlaybackAccess(capturedRecId, abort.signal).then((check) => {
        if (accessCheckAbortRef.current === abort) accessCheckAbortRef.current = null
        if (check.aborted || checkToken !== accessCheckTokenRef.current) return
        if (check.ok || check.networkError || !check.authLost) return
        const latestData = store.getState().pageData
        if (latestData.roomId !== capturedRoomId || playEpochRef.current !== capturedEpoch) return
        const latestItem = getCurrentQueueItem(latestData)
        if (extractControlledRecordingId(latestData.content, latestItem, latestData.queue) !== capturedRecId) return
        onPlaybackAuthLost(check.reason || "当前曲目播放授权已失效，已暂停本机跟听")
      })
      return
    }
    if (msgRes.responseType === "ROOM_INFO") {
      const info = msgRes.roomInfo
      const data = store.getState().pageData
      if (!info || info.roomId !== data.roomId) return
      if (info.deleted) {
        wsReconnectRef.current?.markRoomDeleted()
        store.getState().setPageState(12)
        leaveRoom(false)
        return
      }
      if (typeof info.roomName === "string") {
        store.getState().patchPageData({ roomName: info.roomName })
      }
      if (info.permissions || info.everyoneCanOperatePlayer) {
        store.getState().applyPermissions(info.permissions, info.everyoneCanOperatePlayer)
      }
      store.getState().applyOwnerGuestId(info.ownerGuestId, guestIdRef.current)
      return
    }
    if (msgRes.responseType === "PLAYLIST_IMPORT_PROGRESS") {
      const progress = msgRes.playlistImportProgress
      if (!progress || progress.roomId !== store.getState().pageData.roomId) return
      store.getState().updatePlaylistImportProgress(progress, playlistImportPanelTouchedRef.current)
      if (progress.status === "failed") window.alert(progress.message)
      return
    }
    if (msgRes.responseType === "CHAT_HISTORY") {
      store.getState().setChatHistory(msgRes.chatMessages || [])
      return
    }
    if (msgRes.responseType === "CHAT_MESSAGE") {
      if (!msgRes.chatMessage) return
      store.getState().appendChatMessage(msgRes.chatMessage)
      return
    }
    if (msgRes.responseType === "ROOM_NOTICE_HISTORY") {
      store.getState().setRoomNoticeHistory(msgRes.roomNotices || [])
      return
    }
    if (msgRes.responseType === "ROOM_NOTICE") {
      if (!msgRes.roomNotice) return
      store.getState().appendRoomNotice(msgRes.roomNotice)
      return
    }
    if (msgRes.responseType === "OPERATION_ERROR") {
      const error = msgRes.operationError
      if (!error || error.roomId !== store.getState().pageData.roomId) return
      if (error.operateType === "SET_PLAY_MODE") {
        pendingPlayModeRef.current = null
        store.getState().setPendingPlayMode(undefined)
      }
      if (error.operateType === "CHAT_SEND") {
        store.getState().setChatError(error.message || "消息发送失败")
        return
      }
      showOperateFailed(error.message || "你没有权限执行这个操作。")
    }
  }, [abortPendingAccessCheck, onPlaybackAuthLost, receiveNewStatus, sendWs, showOperateFailed, store, websocket])

  const reconnectWithIdentityRef = useRef<() => Promise<void>>(async () => undefined)

  const connectWebSocket = useCallback((expectedGeneration?: number) => {
    const controller = wsReconnectRef.current
    const capturedRoomId = store.getState().pageData.roomId
    if (!capturedRoomId || store.getState().pageData.state !== 3) return
    if (controller && typeof expectedGeneration === "number" && !controller.isCurrentGeneration(expectedGeneration)) {
      return
    }
    controller?.cancelTimer()
    const triggerReconnect = () => {
      void reconnectWithIdentityRef.current()
    }
    const ws = websocket.connect({
      onMessage: handleWebSocketMessage,
      onClose: (event) => {
        if (!controller) return
        if (store.getState().pageData.roomId !== capturedRoomId) return
        const decision = controller.handleClose(
          { code: event.code, reason: event.reason },
          triggerReconnect,
        )
        if (decision.reason === "auth_invalid") {
          store.getState().setPageState(14)
        }
      },
    })
    if (!ws) {
      controller?.handleReconnectFailure("connect_error", triggerReconnect, expectedGeneration)
      return
    }
    controller?.beginAwaitingSnapshot(DEFAULT_SNAPSHOT_TIMEOUT_MS, () => {
      if (websocket.wsRef.current !== ws) return
      if (store.getState().pageData.roomId !== capturedRoomId || store.getState().pageData.state !== 3) return
      websocket.close(4008, "SNAPSHOT_TIMEOUT")
      controller.handleReconnectFailure("snapshot_timeout", triggerReconnect)
    }, expectedGeneration)
  }, [handleWebSocketMessage, store, websocket])

  const reconnectWithVerifiedIdentity = useCallback(async () => {
    const controller = wsReconnectRef.current
    if (!controller) return
    const data = store.getState().pageData
    if (!data.roomId || data.state !== 3) return
    const capturedRoomId = data.roomId
    const capturedGen = controller.getGeneration()
    const isStillCurrent = () =>
      controller.isCurrentGeneration(capturedGen)
      && store.getState().pageData.roomId === capturedRoomId
      && store.getState().pageData.state === 3
    const retryLater = (kind: "network" | "invalid_response" | "connect_error" | "snapshot_timeout") => {
      if (!isStillCurrent()) return
      controller.handleReconnectFailure(kind, () => {
        void reconnectWithIdentityRef.current()
      }, capturedGen)
    }

    lastHeartbeatStampRef.current = time.getLocalTime()
    let res: Awaited<ReturnType<typeof requestHeartbeat>>
    try {
      res = await requestHeartbeat(capturedRoomId, nickNameRef.current, memberGenerationRef.current)
    } catch {
      retryLater("network")
      return
    }
    if (!isStillCurrent()) return
    if (!res || typeof res.code !== "string") {
      retryLater("invalid_response")
      return
    }
    if (res.code === "E4004") {
      controller.markRoomDeleted()
      store.getState().setPageState(12)
      return
    }
    if (res.code === "E4006") {
      controller.markRoomDeleted()
      store.getState().setPageState(11)
      return
    }
    if (res.code === "E4003") {
      controller.markAuthInvalid()
      store.getState().setPageState(14)
      return
    }
    if (res.code !== "0000") {
      retryLater("invalid_response")
      return
    }
    if (res.data) {
      store.getState().setParticipants(showParticipants(res.data.participants, guestIdRef.current))
      store.getState().applyRoomMeta(res.data, guestIdRef.current)
    }
    try {
      await ensureServerToken()
    } catch {
      retryLater("network")
      return
    }
    if (!isStillCurrent()) return
    connectWebSocket(capturedGen)
  }, [connectWebSocket, store])

  reconnectWithIdentityRef.current = reconnectWithVerifiedIdentity

  const onManualReconnectWs = useCallback(() => {
    wsReconnectRef.current?.triggerManualRetry(() => {
      void reconnectWithIdentityRef.current()
    })
  }, [])

  const enterRoom = useCallback(async () => {
    abortPendingPlaybackResolve()
    store.getState().reset()
    store.getState().setRoomId(roomId)
    store.getState().setPageState(1)
    pausedSecRef.current = 0
    heartbeatNumRef.current = 0
    playEpochRef.current = 1
    hasAppliedInitialPlaybackStatusRef.current = false
    lastAppliedPlaybackSignatureRef.current = ""
    followGuardRef.current.reset()
    wsReconnectRef.current?.resetForEnter()

    const userData = ptUtil.getUserData()
    nickNameRef.current = userData.nickName || ""
    localIdRef.current = userData.nonce || ""

    const res = await requestEnter(roomId, nickNameRef.current)
    const errState = enterResToErrState(res?.code)
    if (errState) {
      store.getState().setPageState(errState)
      return
    }
    if (!res?.data) return

    const roRes = res.data
    guestIdRef.current = roRes.guestId || ""
    memberGenerationRef.current = roRes.memberGeneration || 0
    playEpochRef.current = roRes.playEpoch || 1
    latestStatusRef.current = {
      roomId: roRes.roomId,
      roomName: roRes.roomName,
      content: roRes.content,
      playStatus: roRes.playStatus,
      speedRate: roRes.speedRate,
      operator: roRes.operator,
      contentStamp: roRes.contentStamp,
      operateStamp: roRes.operateStamp,
      playEpoch: roRes.playEpoch,
      queue: roRes.queue,
      currentIndex: roRes.currentIndex,
      currentItemId: roRes.currentItemId,
      playMode: roRes.playMode,
      everyoneCanOperatePlayer: roRes.everyoneCanOperatePlayer,
      permissions: roRes.permissions,
    }
    store.getState().patchPageData({
      state: 3,
      content: roRes.content,
      queue: roRes.queue,
      participants: showParticipants(roRes.participants, guestIdRef.current),
      showMoreBox: handleShowMoreBox(roRes.content),
      followingPaused: false,
      followingPauseReason: "",
    })
    store.getState().applyRoomMeta(roRes, guestIdRef.current)
    const initPlayerAndConnect = (attempt = 0) => {
      if (store.getState().pageData.roomId !== roomId) return
      if (!playerEl.current) {
        if (attempt < 5) window.setTimeout(() => initPlayerAndConnect(attempt + 1), 50)
        return
      }
      createPlayer()
      connectWebSocket()
      startHeartbeat()
    }
    window.setTimeout(() => initPlayerAndConnect(), 0)
  }, [abortPendingPlaybackResolve, connectWebSocket, createPlayer, roomId, store])

  const leaveRoom = useCallback(async (sendLeave = true) => {
    wsReconnectRef.current?.markManualLeave()
    heartbeat.stop()
    websocket.close(1000, "CLIENT_LEAVE")
    abortPendingPlaybackResolve()
    audio.destroyPlayer()
    const generation = memberGenerationRef.current
    memberGenerationRef.current = 0
    playEpochRef.current = 1
    if (sendLeave && store.getState().pageData.roomId && nickNameRef.current) {
      await requestLeave(store.getState().pageData.roomId, nickNameRef.current, generation)
    }
  }, [abortPendingPlaybackResolve, audio, heartbeat, store, websocket])

  const startHeartbeat = useCallback(() => {
    heartbeat.start(async () => {
      heartbeatNumRef.current++
      if (heartbeatNumRef.current > MAX_HB_NUM) {
        store.getState().setPageState(16)
        await leaveRoom(true)
        return
      }

      const now = time.getLocalTime()
      if (lastHeartbeatStampRef.current > 0 && lastHeartbeatStampRef.current + 35000 < now) {
        lastHeartbeatStampRef.current = now
      }
      lastHeartbeatStampRef.current = now

      if (audio.playStatusRef.current === "PAUSED") {
        pausedSecRef.current += util.getEnv().HEARTBEAT_PERIOD
        if (pausedSecRef.current >= PAUSED_IDLE_LEAVE_TIMEOUT_SEC) {
          store.getState().setPageState(17)
          await leaveRoom(true)
          return
        }
      }
      else {
        pausedSecRef.current = 0
      }

      const data = store.getState().pageData
      let res: Awaited<ReturnType<typeof requestHeartbeat>>
      try {
        res = await requestHeartbeat(data.roomId, nickNameRef.current, memberGenerationRef.current)
      } catch {
        return
      }
      if (!res || store.getState().pageData.roomId !== data.roomId) return
      if (res.code === "0000" && res.data) {
        const roRes = res.data
        store.getState().setParticipants(showParticipants(roRes.participants, guestIdRef.current))
        store.getState().applyRoomMeta(roRes, guestIdRef.current)
        const diffLocal = now - lastOperateLocalStampRef.current
        const diffWs = now - lastNewStatusFromWsStampRef.current
        if (diffLocal >= 900 && diffWs >= 900) {
          latestStatusRef.current = {
            roomId: roRes.roomId,
            roomName: roRes.roomName,
            content: roRes.content,
            playStatus: roRes.playStatus,
            speedRate: roRes.speedRate,
            operator: roRes.operator,
            contentStamp: roRes.contentStamp,
            operateStamp: roRes.operateStamp,
            playEpoch: roRes.playEpoch,
            queue: roRes.queue,
            currentIndex: roRes.currentIndex,
            currentItemId: roRes.currentItemId,
            playMode: roRes.playMode,
            everyoneCanOperatePlayer: roRes.everyoneCanOperatePlayer,
            permissions: roRes.permissions,
          }
          await receiveNewStatus("http")
        }
        sendWs({ operateType: "HEARTBEAT" })
      }
      else if (res.code === "E4004") store.getState().setPageState(12)
      else if (res.code === "E4006") store.getState().setPageState(11)
      else if (res.code === "E4003") store.getState().setPageState(14)
    })
  }, [audio.playStatusRef, heartbeat, leaveRoom, receiveNewStatus, sendWs, store])

  const onResumeFollowing = useCallback(async (authorizeTrack?: (trackKey: string) => Promise<boolean>) => {
    const getTrackKey = () => {
      const latest = latestStatusRef.current
      const data = store.getState().pageData
      return latest?.currentItemId
        || data.queue?.currentItemId
        || latest?.content?.recordingId
        || data.content?.recordingId
        || data.content?.audioUrl
        || ""
    }
    const handle = followGuardRef.current.beginResumeFollowing(getTrackKey())
    if (authorizeTrack) {
      const authorized = await authorizeTrack(handle.trackKey)
      if (!authorized) return false
      if (!followGuardRef.current.acceptResumeAuth(handle, getTrackKey())) return false
      store.getState().patchPageData({ followingPaused: false, followingPauseReason: "" })
      hasAppliedInitialPlaybackStatusRef.current = false
      createPlayer()
      await receiveNewStatus("ws")
      return true
    }

    const data = store.getState().pageData
    const currentItem = getCurrentQueueItem(data)
    const resolved = await resolvePersonalPlaybackSource(data.content, currentItem, undefined, data.queue)
    if (!resolved.ok) {
      resolved.revoke()
      store.getState().patchPageData({
        followingPaused: true,
        followingPauseReason: resolved.reason || "播放授权仍未恢复，请确认账号或切换共同可播曲目",
      })
      return false
    }
    if (!followGuardRef.current.acceptResumeAuth(handle, getTrackKey())) {
      resolved.revoke()
      return false
    }
    store.getState().patchPageData({ followingPaused: false, followingPauseReason: "" })
    hasAppliedInitialPlaybackStatusRef.current = false
    createPlayer(resolved)
    await receiveNewStatus("ws")
    return true
  }, [createPlayer, receiveNewStatus, store])

  function collectLatestStatus(expectedEpoch?: number, expectedItemId?: string) {
    if (followGuardRef.current.shouldBlockLocalReport()) return
    const targetEpoch = expectedEpoch ?? playEpochRef.current
    lastOperateLocalStampRef.current = time.getLocalTime()
    if (timeoutCollectRef.current) clearTimeout(timeoutCollectRef.current)
    timeoutCollectRef.current = setTimeout(() => {
      const player = audio.playerRef.current
      if (!player || followGuardRef.current.shouldBlockLocalReport() || shouldSuppressLocalPlaybackReport() || !canControlPlayback()) return
      if (targetEpoch !== playEpochRef.current) return
      const contentStamp = util.numToFix((player.currentTime || 0) * 1000, 0)
      const data = store.getState().pageData
      const itemId = expectedItemId || data.queue?.currentItemId || ""
      sendWs({
        operateType: "SET_PLAYER",
        playStatus: audio.playStatusRef.current,
        speedRate: String(audio.localPlaybackRateRef.current || 1),
        contentStamp,
        playEpoch: targetEpoch,
        ...(itemId ? { itemId } : {}),
        ...(data.amIOwner ? { everyoneCanOperatePlayer: data.everyoneCanOperatePlayer } : {}),
      })
    }, COLLECT_TIMEOUT)
  }

  function sendAdvanceQueue(direction: "next" | "prev" | "auto", expectedEpoch?: number, expectedItemId?: string) {
    const data = store.getState().pageData
    if (!data.queue) return
    const epoch = expectedEpoch ?? playEpochRef.current
    const fromItemId = expectedItemId || data.queue.currentItemId || ""
    sendWs({
      operateType: "ADVANCE_QUEUE",
      direction,
      fromIndex: data.queue.currentIndex,
      playEpoch: epoch,
      ...(fromItemId ? { fromItemId } : {}),
    })
  }

  const onQueueItemTap = useCallback((index: number) => {
    if (!canControlPlayback()) return showOperateFailed("房主已关闭普通成员播放控制权限。")
    sendWs({ operateType: "SET_QUEUE_INDEX", index })
  }, [canControlPlayback, sendWs, showOperateFailed])

  const onQueueAdvance = useCallback((direction: "next" | "prev") => {
    if (!canControlPlayback()) return showOperateFailed("房主已关闭普通成员播放控制权限。")
    sendAdvanceQueue(direction)
  }, [canControlPlayback, showOperateFailed])

  const onQueueRemoveItem = useCallback((item: QueueItem) => {
    if (!canManageQueue()) return showOperateFailed("房主已关闭普通成员管理队列权限。")
    if (!item?.id || !canSendQueueAction()) return
    sendWs({ operateType: "QUEUE_REMOVE_ITEM", itemId: item.id, requestId: nextWsReqId("rm") })
  }, [canManageQueue, canSendQueueAction, nextWsReqId, sendWs, showOperateFailed])

  const onQueueSkipCurrent = useCallback(() => {
    if (!canManageQueue()) return showOperateFailed("房主已关闭普通成员管理队列权限。")
    if (!store.getState().pageData.queue?.items?.length || !canSendQueueAction()) return
    sendWs({ operateType: "QUEUE_SKIP_CURRENT" })
  }, [canManageQueue, canSendQueueAction, sendWs, showOperateFailed, store])

  const onQueuePlayNext = useCallback((item: QueueItem) => {
    if (!canManageQueue()) return showOperateFailed("房主已关闭普通成员管理队列权限。")
    if (!item?.id || !canSendQueueAction()) return
    sendWs({ operateType: "QUEUE_PLAY_NEXT", itemId: item.id, requestId: nextWsReqId("next") })
  }, [canManageQueue, canSendQueueAction, nextWsReqId, sendWs, showOperateFailed])

  const onPlayModeChange = useCallback(() => {
    const data = store.getState().pageData
    if (!data.queue) return
    if (!canControlPlayback()) return showOperateFailed("房主已关闭普通成员播放控制权限。")
    const order: PlayMode[] = ["sequence", "shuffle", "single"]
    const currentMode = data.pendingPlayMode || data.queue.playMode
    const next = order[(order.indexOf(currentMode) + 1) % order.length]
    pendingPlayModeRef.current = {
      value: next,
      until: time.getLocalTime() + PENDING_REMOTE_CONFIRM_MS,
    }
    store.getState().setPendingPlayMode(next)
    const sent = sendWs({ operateType: "SET_PLAY_MODE", playMode: next })
    if (!sent) {
      pendingPlayModeRef.current = null
      store.getState().setPendingPlayMode(undefined)
      showOperateFailed("连接未就绪，请稍后再试。")
      return
    }
    window.setTimeout(() => {
      const pending = pendingPlayModeRef.current
      if (!pending || pending.value !== next || pending.until > time.getLocalTime()) return
      pendingPlayModeRef.current = null
      store.getState().setPendingPlayMode(undefined)
    }, PENDING_REMOTE_CONFIRM_MS + 100)
  }, [canControlPlayback, sendWs, showOperateFailed, store])

  const onAppendQueueByLink = useCallback(async () => {
    if (!canManageQueue() && !canImportPlaylist()) return showOperateFailed("房主已关闭普通成员添加歌曲或导入歌单权限。")
    const link = window.prompt("粘贴单曲或歌单链接")
    if (!link) return
    const res = await requestParse(link)
    if (!res || res.code !== "0000" || !res.data?.audioUrl) {
      window.alert(res?.showMsg || "链接解析失败，请更换链接后再试。")
      return
    }
    const items = contentToQueueItems(res.data)
    if (!items.length) {
      window.alert("没有找到可播放的歌曲。")
      return
    }
    sendWs({ operateType: "APPEND_QUEUE", items, requestId: nextWsReqId("add") })
    if (res.data.pendingPlaylistImport?.link) {
      playlistImportPanelTouchedRef.current = false
      store.getState().patchPageData({
        playlistImportMessage: `已加入 ${items.length} 首，剩余歌曲后台加载中`,
        playlistImportCollapsed: false,
      })
      if (canImportPlaylist()) sendWs({ operateType: "IMPORT_PLAYLIST", link: res.data.pendingPlaylistImport.link })
    }
  }, [canImportPlaylist, canManageQueue, nextWsReqId, sendWs, showOperateFailed, store])

  const onCancelPlaylistImport = useCallback(async () => {
    if (!canImportPlaylist()) return showOperateFailed("房主已关闭普通成员导入歌单权限。")
    if (store.getState().pageData.cancellingPlaylistImport) return
    store.getState().patchPageData({ cancellingPlaylistImport: true })
    try {
      const res = await requestCancelPlaylistImport(store.getState().pageData.roomId)
      if (res?.data) store.getState().updatePlaylistImportProgress(res.data as any, playlistImportPanelTouchedRef.current)
      else if (res?.code === "0000") store.getState().patchPageData({ playlistImportMessage: res.showMsg || "已取消导入任务" })
    }
    finally {
      store.getState().patchPageData({ cancellingPlaylistImport: false })
    }
  }, [canImportPlaylist, showOperateFailed, store])

  const onTogglePlaylistImportPanel = useCallback(() => {
    playlistImportPanelTouchedRef.current = true
    const collapsed = store.getState().pageData.playlistImportCollapsed
    store.getState().patchPageData({ playlistImportCollapsed: !collapsed })
  }, [store])

  const onSendChatMessage = useCallback((content: string): boolean => {
    const sent = sendWs({ operateType: "CHAT_SEND", content })
    if (!sent) store.getState().setChatError("连接未就绪，请稍后再试")
    return sent
  }, [sendWs, store])

  const onClearChatError = useCallback(() => {
    store.getState().setChatError("")
  }, [store])

  const onRoomPermissionChange = useCallback(async (key: "memberCanControlPlayback" | "memberCanManageQueue" | "memberCanImportPlaylist", checked: boolean) => {
    const data = store.getState().pageData
    if (!data.amIOwner) return
    const permissions = { ...data.permissions, [key]: checked }
    const res = await requestSetRoomPermissions(data.roomId, nickNameRef.current, permissions, memberGenerationRef.current)
    if (res?.code !== "0000") return window.alert(res?.showMsg || "权限设置保存失败，请稍后再试。")
    store.getState().applyRoomMeta(res.data, guestIdRef.current)
  }, [store])

  const onTransferOwner = useCallback(async (targetGuestId: string) => {
    const data = store.getState().pageData
    if (!data.amIOwner || !targetGuestId) return
    const target = data.participants.find(item => item.guestId === targetGuestId)
    if (!window.confirm(`确定把房主转让给 ${target?.nickName || "该成员"} 吗？`)) return
    const res = await requestTransferOwner(data.roomId, nickNameRef.current, targetGuestId, memberGenerationRef.current)
    if (res?.code !== "0000") return window.alert(res?.showMsg || "房主转让失败，请稍后再试。")
    store.getState().applyRoomMeta(res.data, guestIdRef.current)
  }, [store])

  const onRoomNameChange = useCallback(async (roomName: string) => {
    const data = store.getState().pageData
    if (!data.amIOwner) return
    const nextName = roomName.trim().slice(0, 30)
    if (!nextName) return window.alert("房间名称不能为空")
    const res = await requestSetRoomName(data.roomId, nickNameRef.current, nextName, memberGenerationRef.current)
    if (res?.code !== "0000") return window.alert(res?.showMsg || "房间名称保存失败，请稍后再试。")
    store.getState().patchPageData({ roomName: res.data?.roomName || nextName })
  }, [store])

  const onDeleteRoom = useCallback(async () => {
    const data = store.getState().pageData
    if (!data.amIOwner || !data.isPersistent) return
    if (!window.confirm("删除后当前房间会失效，同房间用户将无法继续停留。确定删除吗？")) return
    const res = await requestDeleteRoom(data.roomId, nickNameRef.current, memberGenerationRef.current)
    if (res?.code !== "0000") return window.alert(res?.showMsg || "只有房主可以删除这个房间。")
    window.alert("这个常驻房间已删除，即将返回首页。")
    navigate("/")
  }, [navigate, store])

  const toEditMyName = useCallback(async (newName: string) => {
    const data = store.getState().pageData
    if (data.state !== 3) return
    nickNameRef.current = newName
    store.getState().setParticipants(data.participants.map(item => item.isMe ? { ...item, nickName: newName } : item))
    await requestHeartbeat(data.roomId, newName, memberGenerationRef.current)
    const userData = ptUtil.getUserData()
    userData.nickName = newName
    ptUtil.setUserData(userData)
  }, [store])

  useEffect(() => {
    void enterRoom()
    return () => {
      void leaveRoom(true)
    }
  }, [enterRoom, leaveRoom])

  return useMemo(() => ({
    pageData,
    toHome: () => navigate("/"),
    toContact: () => navigate("/contact"),
    toEditMyName,
    onQueueItemTap,
    onQueueAdvance,
    onQueueRemoveItem,
    onQueueSkipCurrent,
    onQueuePlayNext,
    onPlayModeChange,
    onAppendQueueByLink,
    onCancelPlaylistImport,
    onTogglePlaylistImportPanel,
    onRoomPermissionChange,
    onTransferOwner,
    onRoomNameChange,
    onDeleteRoom,
    onSendChatMessage,
    onClearChatError,
    onPlaybackAuthLost,
    onResumeFollowing,
    onManualReconnectWs,
  }), [
    navigate,
    onAppendQueueByLink,
    onCancelPlaylistImport,
    onDeleteRoom,
    onManualReconnectWs,
    onPlaybackAuthLost,
    onResumeFollowing,
    onPlayModeChange,
    onQueueAdvance,
    onQueueItemTap,
    onQueuePlayNext,
    onQueueRemoveItem,
    onQueueSkipCurrent,
    onRoomNameChange,
    onRoomPermissionChange,
    onSendChatMessage,
    onClearChatError,
    onTogglePlaylistImportPanel,
    onTransferOwner,
    pageData,
    toEditMyName,
  ])
}
