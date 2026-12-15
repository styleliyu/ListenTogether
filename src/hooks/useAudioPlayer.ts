import { RefObject, useCallback, useMemo, useRef } from "react"
import Shikwasa from "shikwasa2"
import images from "../images"
import time from "../utils/time"
import util from "../utils/util"
import type { ContentData, PlayStatus, RevokeType, RoomQueue, RoomStatus } from "../types"

type PlayerInstance = any

interface PlayerCallbacks {
  durationchange?: (duration?: number) => void
  pause?: () => void
  playing?: () => void
  ratechange?: () => void
  seeked?: () => void
  ended?: () => void
  prev?: () => void
  next?: () => void
}

const throttleData = {
  canplay: 0,
  play: 0,
  pause: 0,
  speed: 0,
  seek: 0,
}

function checkThrottle(type: keyof typeof throttleData): boolean {
  const now = time.getLocalTime()
  if (now - throttleData[type] < 60) return false
  throttleData[type] = now
  return true
}

export function useAudioPlayer(playerEl: RefObject<HTMLElement>) {
  const playerRef = useRef<PlayerInstance | null>(null)
  const revokeSrcRef = useRef<(() => void) | null>(null)
  const playerInstanceTokenRef = useRef(0)
  const srcDurationRef = useRef(0)
  const playStatusRef = useRef<PlayStatus>("PAUSED")
  const localPlaybackRateRef = useRef(1)
  const readyTokenRef = useRef(0)
  const readyResolveRef = useRef<(value: boolean) => void>(() => undefined)
  const waitReadyRef = useRef<Promise<boolean>>(Promise.resolve(false))
  const remoteFlagsRef = useRef({
    seeking: false,
    playing: false,
    paused: false,
    speed: false,
  })

  const releaseCurrentSource = useCallback(() => {
    const revoke = revokeSrcRef.current
    revokeSrcRef.current = null
    if (revoke) {
      try {
        revoke()
      } catch {
        // Ignore cleanup errors
      }
    }
  }, [])

  const destroyPlayer = useCallback(() => {
    playerInstanceTokenRef.current += 1
    if (playerRef.current) {
      try {
        remoteFlagsRef.current.paused = true
        playerRef.current.pause?.()
        playerRef.current.audio?.pause?.()
      } catch {
        // Ignore pause errors before teardown
      }
      try {
        playerRef.current.destroy()
      } catch {
        // Ignore teardown errors
      }
      playerRef.current = null
    }
    releaseCurrentSource()
  }, [releaseCurrentSource])

  const markReady = useCallback((token: number, ok = true) => {
    if (token !== readyTokenRef.current) return
    readyResolveRef.current(ok)
  }, [])

  const preparePlayer = useCallback((): number => {
    destroyPlayer()
    srcDurationRef.current = 0
    const readyToken = ++readyTokenRef.current
    waitReadyRef.current = new Promise(resolve => {
      readyResolveRef.current = resolve
    })
    return readyToken
  }, [destroyPlayer])

  const cancelLoading = useCallback((readyToken?: number) => {
    if (typeof readyToken === "number") {
      markReady(readyToken, false)
    } else {
      readyResolveRef.current(false)
    }
  }, [markReady])

  const createPlayer = useCallback((
    content: ContentData,
    callbacks: PlayerCallbacks,
    onBeforeClick: (target: string) => boolean,
    resolvedSrc?: string,
    revokeSrc?: () => void,
    existingReadyToken?: number,
  ) => {
    const readyToken = typeof existingReadyToken === "number" ? existingReadyToken : preparePlayer()
    if (readyToken !== readyTokenRef.current) {
      revokeSrc?.()
      return null
    }

    const src = resolvedSrc ?? content.audioUrl
    if (!src) {
      revokeSrc?.()
      markReady(readyToken, false)
      return null
    }

    releaseCurrentSource()
    revokeSrcRef.current = revokeSrc || null
    const instanceToken = ++playerInstanceTokenRef.current
    const isCurrentInstance = () => instanceToken === playerInstanceTokenRef.current

    const player = new Shikwasa({
      container: () => playerEl.current,
      audio: {
        src,
        title: content.title,
        cover: content.imageUrl || images.APP_LOGO,
        artist: content.seriesName,
      },
      themeColor: "var(--text-color)",
      speedOptions: [0.8, 1, 1.2, 1.5, 1.7],
      onBeforeClick,
    })
    playerRef.current = player
    patchSeekButtons(playerEl.current, {
      prev: () => { if (isCurrentInstance()) callbacks.prev?.() },
      next: () => { if (isCurrentInstance()) callbacks.next?.() },
    })
    patchProgressDrag(playerEl.current, player, onBeforeClick)

    player.on("durationchange", (event: any) => {
      if (!isCurrentInstance()) return
      const audio = event?.path?.[0] || event?.srcElement || player?.audio
      const duration = audio?.duration || player?.duration
      if (duration && Number.isFinite(duration)) srcDurationRef.current = duration
      callbacks.durationchange?.(duration)
      markReady(readyToken, true)
    })
    player.on("canplay", () => {
      if (!isCurrentInstance()) return
      const duration = player?.audio?.duration || player?.duration
      if (duration && Number.isFinite(duration)) srcDurationRef.current = duration
      if (!checkThrottle("canplay")) {
        markReady(readyToken, true)
        return
      }
      markReady(readyToken, true)
    })
    player.on("loadeddata", () => {
      if (!isCurrentInstance()) return
      const duration = player?.audio?.duration || player?.duration
      if (duration && Number.isFinite(duration)) srcDurationRef.current = duration
      markReady(readyToken, true)
    })
    player.on("error", () => {
      if (!isCurrentInstance()) return
      markReady(readyToken, false)
    })
    player.on("pause", () => {
      if (!isCurrentInstance()) return
      if (!checkThrottle("pause")) return
      playStatusRef.current = "PAUSED"
      if (remoteFlagsRef.current.paused) {
        remoteFlagsRef.current.paused = false
        return
      }
      callbacks.pause?.()
    })
    player.on("playing", () => {
      if (!isCurrentInstance()) return
      if (!checkThrottle("play")) return
      playStatusRef.current = "PLAYING"
      if (remoteFlagsRef.current.playing) {
        remoteFlagsRef.current.playing = false
        return
      }
      callbacks.playing?.()
    })
    player.on("ratechange", () => {
      if (!isCurrentInstance()) return
      if (!checkThrottle("speed")) return
      if (remoteFlagsRef.current.speed) {
        remoteFlagsRef.current.speed = false
        return
      }
      localPlaybackRateRef.current = Number(player?.playbackRate || 1)
      callbacks.ratechange?.()
    })
    player.on("seeked", () => {
      if (!isCurrentInstance()) return
      if (!checkThrottle("seek")) return
      if (remoteFlagsRef.current.seeking) {
        remoteFlagsRef.current.seeking = false
        return
      }
      callbacks.seeked?.()
    })
    player.on("ended", () => {
      if (!isCurrentInstance()) return
      callbacks.ended?.()
    })

    return player
  }, [markReady, playerEl, preparePlayer, releaseCurrentSource])

  const waitReady = useCallback(() => waitReadyRef.current, [])

  const seekByRemote = useCallback((sec: number) => {
    if (!playerRef.current) return
    remoteFlagsRef.current.seeking = true
    playerRef.current.seek(sec)
  }, [])

  const playByRemote = useCallback(() => {
    if (!playerRef.current) return
    remoteFlagsRef.current.playing = true
    return playerRef.current.play()
  }, [])

  const pauseByRemote = useCallback(() => {
    if (!playerRef.current) return
    remoteFlagsRef.current.paused = true
    playerRef.current.pause()
  }, [])

  const setLocalPlaybackRate = useCallback((rate: number, fromRemote = false) => {
    if (!Number.isFinite(rate) || rate <= 0) return
    localPlaybackRateRef.current = rate
    if (!playerRef.current) return
    if (Number(playerRef.current.playbackRate) === rate) return
    if (fromRemote) remoteFlagsRef.current.speed = true
    playerRef.current.playbackRate = rate
  }, [])

  const applyLocalPlaybackRate = useCallback(() => {
    if (!playerRef.current) return
    const rate = localPlaybackRateRef.current
    if (rate && Number(playerRef.current.playbackRate) !== rate) {
      remoteFlagsRef.current.speed = true
      playerRef.current.playbackRate = rate
    }
  }, [])

  return useMemo(() => ({
    playerRef,
    srcDurationRef,
    playStatusRef,
    localPlaybackRateRef,
    preparePlayer,
    cancelLoading,
    createPlayer,
    destroyPlayer,
    waitReady,
    seekByRemote,
    playByRemote,
    pauseByRemote,
    setLocalPlaybackRate,
    applyLocalPlaybackRate,
  }), [
    applyLocalPlaybackRate,
    cancelLoading,
    createPlayer,
    destroyPlayer,
    pauseByRemote,
    playByRemote,
    preparePlayer,
    seekByRemote,
    setLocalPlaybackRate,
    waitReady,
  ])
}

export function getRemoteCurrentTime(newStatus: RoomStatus, srcDuration: number): number {
  const { playStatus, contentStamp, operateStamp, speedRate } = newStatus
  if (playStatus === "PAUSED") return contentStamp
  const rate = Number(speedRate)
  const srcMs = srcDuration * 1000
  const now = time.getTime()
  const remoteMs = ((now - operateStamp) * rate) + contentStamp
  return srcMs > 0 && remoteMs >= srcMs ? srcMs : remoteMs
}

export function getReSeek(
  latestStatus: RoomStatus,
  srcDuration: number,
  currentTime: number,
  revokeType: RevokeType,
): number {
  const threshold = latestStatus.playStatus === "PAUSED" ? 1001 : revokeType === "http" ? 2200 : 1100
  const remoteMs = getRemoteCurrentTime(latestStatus, srcDuration)
  const localMs = currentTime * 1000
  if (Math.abs(remoteMs - localMs) < threshold) return -1
  let currentSec = (remoteMs / 1000) + 0.1
  currentSec = util.numToFix(currentSec, 3)
  return srcDuration > 0 && currentSec > srcDuration ? srcDuration : currentSec
}

export function getPlayingTrackIdentity(content?: ContentData, queue?: RoomQueue) {
  const itemById = queue?.currentItemId
    ? queue.items.find(item => item.id === queue.currentItemId)
    : undefined
  const currentItem = itemById || queue?.items?.[queue.currentIndex]
  if (currentItem) {
    const audioUrl = (currentItem.audioUrl || "").trim()
    const recordingId = (currentItem.recordingId || "").trim()
    const id = queue?.currentItemId || currentItem.id
    return { id, recordingId, audioUrl, hasStableId: true }
  }
  if (queue && queue.items.length === 0) {
    return { id: "__empty_queue__", recordingId: "", audioUrl: "", hasStableId: true }
  }
  const audioUrl = (content?.audioUrl || "").trim()
  const recordingId = (content?.recordingId || "").trim()
  const id = `${content?.sourceType || "audio"}:${recordingId || content?.linkUrl || audioUrl}`
  return { id, recordingId, audioUrl, hasStableId: false }
}

export function isSamePlayingTrack(
  oldContent?: ContentData,
  oldQueue?: RoomQueue,
  newContent?: ContentData,
  newQueue?: RoomQueue,
): boolean {
  const oldTrack = getPlayingTrackIdentity(oldContent, oldQueue)
  const newTrack = getPlayingTrackIdentity(newContent, newQueue)
  if (
    oldTrack.recordingId
    && newTrack.recordingId
    && oldTrack.recordingId === newTrack.recordingId
    && (!oldTrack.hasStableId || !newTrack.hasStableId)
  ) {
    return true
  }
  if (
    oldTrack.audioUrl
    && newTrack.audioUrl
    && oldTrack.audioUrl === newTrack.audioUrl
    && oldTrack.recordingId === newTrack.recordingId
    && (!oldTrack.hasStableId || !newTrack.hasStableId)
  ) {
    return true
  }
  return oldTrack.id === newTrack.id
    && oldTrack.recordingId === newTrack.recordingId
    && oldTrack.audioUrl === newTrack.audioUrl
}

export function isSameQueueItems(a?: RoomQueue, b?: RoomQueue): boolean {
  if (!a || !b) return a === b
  if (a.currentIndex !== b.currentIndex) return false
  if ((a.currentItemId || "") !== (b.currentItemId || "")) return false
  if (a.playMode !== b.playMode) return false
  if (a.items.length !== b.items.length) return false
  return a.items.every((item, index) => {
    const next = b.items[index]
    return item.id === next.id
      && (item.recordingId || "") === (next.recordingId || "")
      && (item.audioUrl || "") === (next.audioUrl || "")
  })
}

function patchSeekButtons(container: HTMLElement | null, callbacks: PlayerCallbacks): void {
  if (!container) return
  patchQueueButton(container.querySelector<HTMLButtonElement>(".shk-btn_backward"), "上一首", prevIcon(), () => callbacks.prev?.())
  patchQueueButton(container.querySelector<HTMLButtonElement>(".shk-btn_forward"), "下一首", nextIcon(), () => callbacks.next?.())
}

function patchQueueButton(btn: HTMLButtonElement | null, label: string, icon: string, callback: () => void): void {
  if (!btn) return
  btn.title = label
  btn.setAttribute("aria-label", label)
  btn.innerHTML = icon
  btn.addEventListener("click", (event) => {
    event.preventDefault()
    event.stopImmediatePropagation()
    callback()
  }, true)
}

function patchProgressDrag(container: HTMLElement | null, player: PlayerInstance, onBeforeClick: (target: string) => boolean): void {
  if (!container) return
  const bar = container.querySelector<HTMLElement>(".shk-bar_wrap")
  if (!bar) return
  let dragging = false
  const previewByClientX = (clientX: number, commit: boolean) => {
    const duration = Number(player.duration || player.audio?.duration || 0)
    if (!Number.isFinite(duration) || duration <= 0) return
    const rect = bar.getBoundingClientRect()
    const percent = Math.min(1, Math.max(0, (clientX - rect.left) / rect.width))
    const nextSec = duration * percent
    updateProgressPreview(container, percent, nextSec)
    if (commit) player.seek(nextSec)
  }
  const onPointerMove = (event: PointerEvent) => {
    if (dragging) previewByClientX(event.clientX, false)
  }
  const onPointerUp = (event: PointerEvent) => {
    if (!dragging) return
    dragging = false
    previewByClientX(event.clientX, true)
    window.removeEventListener("pointermove", onPointerMove, true)
    window.removeEventListener("pointerup", onPointerUp, true)
  }
  bar.addEventListener("pointerdown", (event: PointerEvent) => {
    if (event.button !== 0) return
    event.preventDefault()
    event.stopImmediatePropagation()
    if (!onBeforeClick("seek")) return
    dragging = true
    previewByClientX(event.clientX, false)
    window.addEventListener("pointermove", onPointerMove, true)
    window.addEventListener("pointerup", onPointerUp, true)
  }, true)
}

function updateProgressPreview(container: HTMLElement, percent: number, nextSec: number): void {
  const played = container.querySelector<HTMLElement>(".shk-bar_played")
  if (played) {
    played.style.width = `${Math.round(percent * 10000) / 100}%`
    played.setAttribute("aria-valuenow", String(percent))
  }
  const nowText = container.querySelector<HTMLElement>(".shk-time_now")
  if (nowText) nowText.textContent = formatSecond(nextSec)
}

function formatSecond(value: number): string {
  const sec = Math.max(0, Math.round(value))
  const hour = Math.floor(sec / 3600)
  const minute = Math.floor((sec - hour * 3600) / 60)
  const second = sec - hour * 3600 - minute * 60
  const mm = `${minute}`.padStart(2, "0")
  const ss = `${second}`.padStart(2, "0")
  if (hour <= 0) return `${mm}:${ss}`
  return `${`${hour}`.padStart(2, "0")}:${mm}:${ss}`
}

function prevIcon(): string {
  return `<svg viewBox="0 0 64 64" aria-hidden="true"><path d="M14 10a4 4 0 0 1 4 4v14L48 10.8a4 4 0 0 1 6 3.5v35.4a4 4 0 0 1-6 3.5L18 36v14a4 4 0 0 1-8 0V14a4 4 0 0 1 4-4z"/></svg>`
}

function nextIcon(): string {
  return `<svg viewBox="0 0 64 64" aria-hidden="true"><path d="M50 10a4 4 0 0 0-4 4v14L16 10.8a4 4 0 0 0-6 3.5v35.4a4 4 0 0 0 6 3.5L46 36v14a4 4 0 0 0 8 0V14a4 4 0 0 0-4-4z"/></svg>`
}
