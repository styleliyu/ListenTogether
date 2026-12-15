import util from "../utils/util"
import { clearServerSession, ensureServerToken } from "./session"

export interface DjRoomStateView {
  roomId: string
  enabled: boolean
  generation: number
  memberVersion: number
  queueVersion: number
  voteRoundId?: string
  remainingAfterCurrent: number
  targetBuffer: number
  status: string
  statusMessage: string
}

export interface RecommendCandidateItem {
  recordingId: string
  title: string
  artist: string
  versionLabel: string
  durationMs: number
  sourceKind: string
  commonPlayable: boolean
  playableMemberCount: number
  voteCount: number
  groupScore: number
  roomReasons: string[]
}

export interface GroupRecommendView {
  roomId: string
  roundId: string
  activeListenerCount: number
  modelVersion: string
  cacheHit: boolean
  emptyReason?: string | null
  notice?: string | null
  suggestSelfHostedCatalog: boolean
  candidates: RecommendCandidateItem[]
}

export interface VoteTallyItem {
  recordingId: string
  voteCount: number
  myVoted: boolean
}

export interface RoomVotesState {
  roomId: string
  roundId: string
  activeMemberCount: number
  tallies: VoteTallyItem[]
}

function apiBase(): string {
  return (util.getEnv().API_URL || "/api").replace(/\/+$/, "")
}

async function authedJson<T>(path: string, init: RequestInit = {}): Promise<{ ok: boolean; code: string; showMsg?: string; data?: T }> {
  const token = await ensureServerToken()
  const headers: Record<string, string> = {
    ...(init.headers as Record<string, string> | undefined),
  }
  if (token) headers.Authorization = `Bearer ${token}`
  if (init.body && !headers["Content-Type"]) headers["Content-Type"] = "application/json"

  try {
    const res = await fetch(`${apiBase()}${path}`, { ...init, headers })
    if (res.status === 401) clearServerSession()
    const json = await res.json()
    return {
      ok: res.ok && json?.code === "0000",
      code: json?.code || `HTTP_${res.status}`,
      showMsg: json?.showMsg,
      data: json?.data as T | undefined,
    }
  } catch {
    return { ok: false, code: "NETWORK_ERROR", showMsg: "服务暂不可用，请继续手动播放" }
  }
}

export async function fetchDjState(roomId: string) {
  return authedJson<DjRoomStateView>(`/dj/rooms/${encodeURIComponent(roomId)}`, { method: "GET" })
}

export async function toggleRoomDj(roomId: string, enabled: boolean, targetBuffer = 2) {
  return authedJson<DjRoomStateView>(`/dj/rooms/${encodeURIComponent(roomId)}/toggle`, {
    method: "POST",
    body: JSON.stringify({ enabled, targetBuffer }),
  })
}

export async function triggerDjTick(roomId: string) {
  return authedJson<{ appended: boolean; outcomeCode: string; message: string; djState?: DjRoomStateView }>(
    `/dj/rooms/${encodeURIComponent(roomId)}/tick`,
    {
      method: "POST",
      body: JSON.stringify({}),
    },
  )
}

export async function fetchGroupRecommendations(roomId: string, roundId?: string, excludeRecordingIds: string[] = []) {
  return authedJson<GroupRecommendView>(`/recommend/rooms/${encodeURIComponent(roomId)}/candidates`, {
    method: "POST",
    body: JSON.stringify({ roundId: roundId || "", excludeRecordingIds, topK: 5, commitExposure: false }),
  })
}

export async function fetchRoomVotes(roomId: string, roundId?: string) {
  const qs = roundId ? `?roundId=${encodeURIComponent(roundId)}` : ""
  return authedJson<RoomVotesState>(`/recommend/rooms/${encodeURIComponent(roomId)}/votes${qs}`, { method: "GET" })
}

export async function castRoomVote(roomId: string, recordingId: string, roundId?: string) {
  return authedJson<RoomVotesState>(`/recommend/rooms/${encodeURIComponent(roomId)}/votes`, {
    method: "POST",
    body: JSON.stringify({ recordingId, roundId: roundId || "" }),
  })
}

export async function withdrawRoomVote(roomId: string, recordingId: string, roundId?: string) {
  const qs = roundId ? `?roundId=${encodeURIComponent(roundId)}` : ""
  return authedJson<RoomVotesState>(
    `/recommend/rooms/${encodeURIComponent(roomId)}/votes/${encodeURIComponent(recordingId)}${qs}`,
    { method: "DELETE" },
  )
}
