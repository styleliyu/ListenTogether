import util from "../utils/util"
import ptUtil from "../utils/pt-util"

export interface ServerSession {
  token: string
  userId: string
  legacyLocalId: string
  expiresAt: number
}

const SESSION_STORAGE_KEY = "acl_server_session_v1"

let cachedSession: ServerSession | null = null
let inflightSession: Promise<ServerSession | null> | null = null

function apiBase(): string {
  return (util.getEnv().API_URL || "/api").replace(/\/+$/, "")
}

function readStoredSession(legacyId: string): ServerSession | null {
  try {
    const raw = window.sessionStorage.getItem(SESSION_STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Partial<ServerSession>
    if (
      parsed?.token
      && parsed.userId
      && parsed.legacyLocalId === legacyId
      && typeof parsed.expiresAt === "number"
      && parsed.expiresAt > Date.now() + 30_000
    ) {
      return parsed as ServerSession
    }
  } catch {
    // Ignore storage unavailability
  }
  return null
}

function persistSession(session: ServerSession | null): void {
  try {
    if (!session) {
      window.sessionStorage.removeItem(SESSION_STORAGE_KEY)
    } else {
      window.sessionStorage.setItem(SESSION_STORAGE_KEY, JSON.stringify(session))
    }
  } catch {
    // Ignore storage unavailability
  }
}

export function clearServerSession(): void {
  cachedSession = null
  persistSession(null)
}

export function getCachedServerToken(): string | null {
  const legacyId = (ptUtil.getUserData().nonce as string) || ""
  if (cachedSession && cachedSession.legacyLocalId === legacyId && cachedSession.expiresAt > Date.now() + 30_000) {
    return cachedSession.token
  }
  const stored = legacyId ? readStoredSession(legacyId) : null
  if (stored) {
    cachedSession = stored
    return stored.token
  }
  return null
}

export async function ensureServerSession(forceRefresh = false): Promise<ServerSession | null> {
  const userData = ptUtil.getUserData()
  const legacyId = (userData.nonce as string) || ""
  if (!legacyId) return null

  if (!forceRefresh) {
    if (cachedSession && cachedSession.legacyLocalId === legacyId && cachedSession.expiresAt > Date.now() + 30_000) {
      return cachedSession
    }
    const stored = readStoredSession(legacyId)
    if (stored) {
      cachedSession = stored
      return stored
    }
  }

  if (inflightSession && !forceRefresh) return inflightSession

  inflightSession = (async () => {
    try {
      const nickName = (userData.nickName as string) || "听众"
      const res = await fetch(`${apiBase()}/auth/session`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ nickName, legacyLocalId: legacyId }),
      })
      if (!res.ok) return null
      const json = await res.json()
      if (json?.code === "0000" && json?.data?.token) {
        const session: ServerSession = {
          token: json.data.token,
          userId: json.data.userId || "",
          legacyLocalId: legacyId,
          expiresAt: json.data.expiresAt || Date.now() + 3_600_000,
        }
        cachedSession = session
        persistSession(session)
        return session
      }
    } catch {
      // Fallback gracefully if session endpoint is temporarily unreachable
    }
    return null
  })()

  try {
    return await inflightSession
  } finally {
    inflightSession = null
  }
}

export async function ensureServerToken(forceRefresh = false): Promise<string | null> {
  const session = await ensureServerSession(forceRefresh)
  return session?.token || null
}

export async function logoutServerSession(): Promise<void> {
  const token = getCachedServerToken()
  clearServerSession()
  if (!token) return
  try {
    await fetch(`${apiBase()}/auth/logout`, {
      method: "POST",
      headers: { Authorization: `Bearer ${token}` },
    })
  } catch {
    // Ignore network errors during logout cleanup
  }
}
