import util from "../utils/util"
import { clearServerSession, ensureServerToken } from "./session"

export interface AgentPlannedOperation {
  op: "ADD" | "REMOVE" | "KEEP" | "MOVE_NEXT"
  itemId?: string | null
  recordingId?: string | null
  title: string
  artist: string
  versionLabel?: string
  sourceType?: string
  audioUrl?: string
  playableStatus?: string
  commonPlayable?: boolean | null
  reason: string
}

export interface AgentPlanView {
  planId: string
  roomId: string
  parentPlanId?: string | null
  actionType: string
  status: string
  expectedQueueVersion: number
  requestId: string
  summary: string
  operations: AgentPlannedOperation[]
  unknownConditions: string[]
  warnings: string[]
  modelVersion: string
  promptVersion: string
  expiresAt: number
}

export interface AgentCommitRes {
  code: string
  showMsg?: string
  data?: {
    ok: boolean
    httpStatus: number
    code: string
    message: string
    newQueueVersion: number
    addedCount: number
    removedCount: number
    replayedFromReceipt: boolean
  }
}

function apiBase(): string {
  return (util.getEnv().API_URL || "/api").replace(/\/+$/, "")
}

async function authHeaders(extra: Record<string, string> = {}): Promise<Record<string, string>> {
  const token = await ensureServerToken()
  const headers: Record<string, string> = { ...extra }
  if (token) headers.Authorization = `Bearer ${token}`
  return headers
}

export async function previewAgentPlanStream(
  input: { roomId: string; prompt: string; parentPlanId?: string },
  onProgress: (stage: string, message: string) => void,
): Promise<{ ok: true; plan: AgentPlanView } | { ok: false; code: string; message: string; failedStage?: string }> {
  const response = await fetch(`${apiBase()}/agent/preview/stream`, {
    method: "POST",
    headers: await authHeaders({
      "Content-Type": "application/json",
      Accept: "text/event-stream",
    }),
    body: JSON.stringify({
      roomId: input.roomId,
      prompt: input.prompt,
      parentPlanId: input.parentPlanId || "",
    }),
  })
  if (response.status === 401) clearServerSession()

  if (!response.ok || !response.body) {
    return { ok: false, code: "E5000", message: "助手服务暂不可用，请继续手动点歌" }
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder("utf-8")
  let buffer = ""
  let eventName = "message"
  let dataLines: string[] = []
  let finalResult: { ok: true; plan: AgentPlanView } | { ok: false; code: string; message: string; failedStage?: string } | null = null

  const flushEvent = () => {
    if (!dataLines.length) return
    const raw = dataLines.join("\n")
    dataLines = []
    try {
      const parsed = JSON.parse(raw)
      if (eventName === "progress") {
        onProgress(parsed.stage || "", parsed.message || "正在处理…")
      } else if (eventName === "plan" && parsed.code === "0000" && parsed.data) {
        finalResult = { ok: true, plan: parsed.data as AgentPlanView }
      } else if (eventName === "error") {
        finalResult = {
          ok: false,
          code: parsed.code || "E4000",
          message: parsed.showMsg || "生成预览失败",
          failedStage: parsed.failedStage,
        }
      }
    } catch {
      // Ignore malformed SSE fragment
    }
    eventName = "message"
  }

  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    const lines = buffer.split(/\r?\n/)
    buffer = lines.pop() || ""
    for (const line of lines) {
      if (line === "") {
        flushEvent()
      } else if (line.startsWith("event:")) {
        eventName = line.slice(6).trim()
      } else if (line.startsWith("data:")) {
        dataLines.push(line.slice(5).trim())
      }
    }
  }
  flushEvent()
  return finalResult || { ok: false, code: "E5000", message: "未收到预览结果，请重试" }
}

export async function confirmAgentPlan(planId: string, requestId: string): Promise<AgentCommitRes> {
  const response = await fetch(`${apiBase()}/agent/plans/${encodeURIComponent(planId)}/confirm`, {
    method: "POST",
    headers: await authHeaders({ "Content-Type": "application/json" }),
    body: JSON.stringify({ requestId }),
  })
  if (response.status === 401) clearServerSession()
  return await response.json() as AgentCommitRes
}

export async function cancelAgentPlan(planId: string): Promise<{ code: string; showMsg?: string }> {
  const response = await fetch(`${apiBase()}/agent/plans/${encodeURIComponent(planId)}/cancel`, {
    method: "POST",
    headers: await authHeaders({ "Content-Type": "application/json" }),
    body: JSON.stringify({}),
  })
  if (response.status === 401) clearServerSession()
  return await response.json() as { code: string; showMsg?: string }
}

export async function getAgentReceipt(roomId: string, requestId: string): Promise<AgentCommitRes | null> {
  const response = await fetch(`${apiBase()}/agent/receipts/${encodeURIComponent(roomId)}/${encodeURIComponent(requestId)}`, {
    method: "GET",
    headers: await authHeaders(),
  })
  if (response.status === 401) clearServerSession()
  if (!response.ok) return null
  return await response.json() as AgentCommitRes
}
