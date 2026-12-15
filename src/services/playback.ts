import util from "../utils/util"
import { ensureServerToken } from "./session"
import type { ContentData, QueueItem, RoomQueue } from "../types"

export interface ResolvedPlaybackSource {
  ok: boolean
  src?: string
  controlled: boolean
  recordingId?: string
  status?: number
  reason?: string
  authLost?: boolean
  aborted?: boolean
  hasSelfHostedAlternative?: boolean
  revoke: () => void
}

export interface PlaybackAccessCheckResult {
  ok: boolean
  recordingId: string
  status?: number
  reason?: string
  authLost: boolean
  networkError: boolean
  aborted?: boolean
  hasSelfHostedAlternative?: boolean
}

const CATALOG_PLAYBACK_RE = /\/api\/catalog\/recordings\/([^/?#]+)\/playback(?:\?.*)?$/

function apiBase(): string {
  return (util.getEnv().API_URL || "/api").replace(/\/+$/, "")
}

function resolveApiPath(path: string): string {
  if (/^https?:\/\//i.test(path)) return path
  const base = apiBase()
  if (path.startsWith("/api/") && base.endsWith("/api")) {
    return `${base.slice(0, -4)}${path}`
  }
  if (path.startsWith("/")) return path
  return `${base}/${path}`
}

export function extractControlledRecordingId(
  content?: ContentData,
  currentItem?: QueueItem,
  queue?: RoomQueue,
): string {
  if (currentItem) {
    const itemRecId = (currentItem.recordingId || "").trim()
    if (itemRecId) return itemRecId
    const itemUrl = (currentItem.audioUrl || "").trim()
    const match = itemUrl.match(CATALOG_PLAYBACK_RE)
    return match?.[1] ? decodeURIComponent(match[1]) : ""
  }
  if (queue && queue.items.length === 0) {
    return ""
  }
  const directId = (content?.recordingId || "").trim()
  if (directId) return directId
  const candidateUrl = content?.audioUrl || ""
  const match = candidateUrl.match(CATALOG_PLAYBACK_RE)
  return match?.[1] ? decodeURIComponent(match[1]) : ""
}

export function extractDirectAudioUrl(
  content?: ContentData,
  currentItem?: QueueItem,
  queue?: RoomQueue,
): string {
  if (currentItem) {
    return (currentItem.audioUrl || "").trim()
  }
  if (queue && queue.items.length === 0) {
    return ""
  }
  return (content?.audioUrl || "").trim()
}

export function hasPlayableTrackReference(
  content?: ContentData,
  currentItem?: QueueItem,
  queue?: RoomQueue,
): boolean {
  if (extractControlledRecordingId(content, currentItem, queue)) return true
  return Boolean(extractDirectAudioUrl(content, currentItem, queue))
}

/**
 * Verifies whether the current listener still holds live playback permission for a
 * controlled recording without tearing down or refetching an already-playing blob
 * when the listener (e.g. uploader) remains authorized or when only a transient
 * network error occurs.
 */
export async function verifyPersonalPlaybackAccess(
  recordingId: string,
  signal?: AbortSignal,
): Promise<PlaybackAccessCheckResult> {
  const cleanId = (recordingId || "").trim()
  if (!cleanId) {
    return { ok: true, recordingId: cleanId, authLost: false, networkError: false }
  }

  let token: string | null = null
  try {
    token = await ensureServerToken()
  } catch (err: any) {
    if (signal?.aborted || err?.name === "AbortError") {
      return { ok: false, recordingId: cleanId, authLost: false, networkError: false, aborted: true }
    }
    return {
      ok: false,
      recordingId: cleanId,
      authLost: false,
      networkError: true,
      reason: "网络波动，暂无法校验播放会话",
    }
  }
  if (signal?.aborted) {
    return { ok: false, recordingId: cleanId, authLost: false, networkError: false, aborted: true }
  }
  if (!token) {
    return {
      ok: false,
      recordingId: cleanId,
      status: 401,
      authLost: true,
      networkError: false,
      reason: "未获取有效播放会话，已暂停本机跟听",
    }
  }

  let res: Response
  try {
    res = await fetch(`${apiBase()}/catalog/recordings/${encodeURIComponent(cleanId)}/playback`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({}),
      signal,
      cache: "no-store",
    })
  } catch (err: any) {
    if (signal?.aborted || err?.name === "AbortError") {
      return { ok: false, recordingId: cleanId, authLost: false, networkError: false, aborted: true }
    }
    return {
      ok: false,
      recordingId: cleanId,
      authLost: false,
      networkError: true,
      reason: "网络波动，暂无法校验播放授权",
    }
  }

  if (res.status >= 500) {
    return {
      ok: false,
      recordingId: cleanId,
      status: res.status,
      authLost: false,
      networkError: true,
      reason: "播放授权校验服务暂时不可用",
    }
  }

  let body: any = null
  try {
    body = await res.json()
  } catch {
    body = null
  }

  if (res.ok && body?.code === "0000" && body?.data?.streamUrl) {
    return { ok: true, recordingId: cleanId, status: res.status, authLost: false, networkError: false }
  }

  const explicitAuthDenied = res.status === 401 || res.status === 403
    || body?.code === "E4001" || body?.code === "E4003"
  return {
    ok: false,
    recordingId: cleanId,
    status: res.status,
    authLost: explicitAuthDenied,
    networkError: !explicitAuthDenied,
    reason: body?.showMsg
      || body?.data?.reason
      || (res.status === 401 ? "播放会话已失效，已暂停本机跟听" : "当前曲目播放授权已取消，已暂停本机跟听"),
    hasSelfHostedAlternative: Boolean(body?.data?.hasSelfHostedAlternative),
  }
}

/**
 * Resolves a playable local audio src for the current listener without ever leaking
 * personal playback tickets, Bearer tokens, or private stream URLs into room state or broadcasts.
 */
export async function resolvePersonalPlaybackSource(
  content?: ContentData,
  currentItem?: QueueItem,
  signal?: AbortSignal,
  queue?: RoomQueue,
): Promise<ResolvedPlaybackSource> {
  const noopRevoke = () => undefined
  const recordingId = extractControlledRecordingId(content, currentItem, queue)

  if (!recordingId) {
    const directUrl = extractDirectAudioUrl(content, currentItem, queue)
    if (!directUrl) {
      return { ok: false, controlled: false, reason: "当前曲目缺少可播放音频地址", authLost: false, revoke: noopRevoke }
    }
    return { ok: true, src: directUrl, controlled: false, revoke: noopRevoke }
  }

  const token = await ensureServerToken()
  if (signal?.aborted) {
    return { ok: false, controlled: true, recordingId, aborted: true, revoke: noopRevoke }
  }
  if (!token) {
    return {
      ok: false,
      controlled: true,
      recordingId,
      status: 401,
      reason: "未获取有效播放会话，已暂停本机跟听",
      authLost: true,
      revoke: noopRevoke,
    }
  }

  let ticketRes: Response
  try {
    ticketRes = await fetch(`${apiBase()}/catalog/recordings/${encodeURIComponent(recordingId)}/playback`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({}),
      signal,
      cache: "no-store",
    })
  } catch (err: any) {
    if (signal?.aborted || err?.name === "AbortError") {
      return { ok: false, controlled: true, recordingId, aborted: true, revoke: noopRevoke }
    }
    return {
      ok: false,
      controlled: true,
      recordingId,
      reason: "申请播放授权失败，请稍后重试",
      authLost: true,
      revoke: noopRevoke,
    }
  }

  let ticketJson: any = null
  try {
    ticketJson = await ticketRes.json()
  } catch {
    ticketJson = null
  }

  if (!ticketRes.ok || ticketJson?.code !== "0000" || !ticketJson?.data?.streamUrl) {
    const reason = ticketJson?.showMsg
      || ticketJson?.data?.reason
      || (ticketRes.status === 401 ? "播放会话已失效，请恢复跟听重新授权" : "当前账号暂无该曲目播放授权，已暂停本机跟听")
    return {
      ok: false,
      controlled: true,
      recordingId,
      status: ticketRes.status,
      reason,
      authLost: true,
      hasSelfHostedAlternative: Boolean(ticketJson?.data?.hasSelfHostedAlternative),
      revoke: noopRevoke,
    }
  }

  const streamUrl = resolveApiPath(String(ticketJson.data.streamUrl))
  let streamRes: Response
  try {
    streamRes = await fetch(streamUrl, {
      method: "GET",
      headers: { Authorization: `Bearer ${token}` },
      signal,
      cache: "no-store",
    })
  } catch (err: any) {
    if (signal?.aborted || err?.name === "AbortError") {
      return { ok: false, controlled: true, recordingId, aborted: true, revoke: noopRevoke }
    }
    return {
      ok: false,
      controlled: true,
      recordingId,
      reason: "个人音频流拉取失败，请恢复跟听重试",
      authLost: true,
      revoke: noopRevoke,
    }
  }

  if (!streamRes.ok) {
    const authLost = streamRes.status === 401 || streamRes.status === 403
    return {
      ok: false,
      controlled: true,
      recordingId,
      status: streamRes.status,
      reason: authLost ? "个人播放票据已失效或权限已撤销，已暂停本机跟听" : "个人音频流暂时不可用",
      authLost,
      revoke: noopRevoke,
    }
  }

  let blob: Blob
  try {
    blob = await streamRes.blob()
  } catch (err: any) {
    if (signal?.aborted || err?.name === "AbortError") {
      return { ok: false, controlled: true, recordingId, aborted: true, revoke: noopRevoke }
    }
    return {
      ok: false,
      controlled: true,
      recordingId,
      reason: "音频数据读取中断，请恢复跟听重试",
      authLost: false,
      revoke: noopRevoke,
    }
  }

  if (signal?.aborted) {
    return { ok: false, controlled: true, recordingId, aborted: true, revoke: noopRevoke }
  }

  const objectUrl = URL.createObjectURL(blob)
  let revoked = false
  return {
    ok: true,
    src: objectUrl,
    controlled: true,
    recordingId,
    status: streamRes.status,
    revoke: () => {
      if (revoked) return
      revoked = true
      try {
        URL.revokeObjectURL(objectUrl)
      } catch {
        // Ignore cleanup errors
      }
    },
  }
}
