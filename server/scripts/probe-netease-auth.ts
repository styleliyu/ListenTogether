import { randomUUID } from "node:crypto"
import type {
  NeteaseAuthRepository,
  NeteaseAuthSessionRecord
} from "../src/repositories/types"
import { NeteaseAuthService } from "../src/music/neteaseAuthService"
import { NeteaseOpenApiClient } from "../src/music/neteaseOpenApiClient"
import { neteaseOpenApiConfig } from "../src/music/neteaseOpenApiConfig"

class MemoryAuthRepository implements NeteaseAuthRepository {
  private readonly records = new Map<string, NeteaseAuthSessionRecord>()

  async getByClientId(clientId: string): Promise<NeteaseAuthSessionRecord | undefined> {
    const record = this.records.get(clientId)
    return record ? { ...record } : undefined
  }

  async save(record: NeteaseAuthSessionRecord): Promise<void> {
    this.records.set(record.clientId, { ...record })
  }

  async deleteByClientId(clientId: string): Promise<boolean> {
    return this.records.delete(clientId)
  }
}

function delay(ms: number): Promise<void> {
  return new Promise(resolve => setTimeout(resolve, ms))
}

async function main(): Promise<void> {
  if (!neteaseOpenApiConfig.enabled) {
    throw new Error("NetEase OpenAPI is disabled")
  }

  const client = new NeteaseOpenApiClient(neteaseOpenApiConfig)
  const service = new NeteaseAuthService(
    neteaseOpenApiConfig,
    client,
    new MemoryAuthRepository()
  )
  const clientId = `functional-gate-${randomUUID()}`
  const started = await service.startQrLogin(clientId)
  console.log(JSON.stringify({ event: "QR_READY", ...started }))

  if (!started.loginId) throw new Error("QR login did not return a loginId")
  const deadline = Date.now() + 3 * 60 * 1000
  let lastStatus = started.status

  while (Date.now() < deadline) {
    await delay(2000)
    const status = await service.pollQrLogin(clientId, started.loginId)
    if (status.status !== lastStatus || status.status === "authorized") {
      console.log(JSON.stringify({ event: "QR_STATUS", ...status }))
      lastStatus = status.status
    }
    if (status.status === "authorized") {
      const accessToken = await service.getAccessToken(clientId)
      if (!accessToken) throw new Error("Authorized session did not retain an access token")
      const search = await client.request<{ code?: number; message?: string; data?: unknown }>({
        path: "/openapi/music/basic/search/song/get/v2",
        method: "POST",
        accessToken,
        bizContent: { keyword: "晴天", limit: 1, offset: 0 }
      })
      console.log(JSON.stringify({
        event: "AUTHENTICATED_SEARCH",
        code: search.code,
        message: search.message ?? "",
        hasData: search.data != null
      }))
      await service.logout(clientId)
      return
    }
    if (status.status === "expired" || status.status === "failed") {
      throw new Error(status.message || `QR login ended with ${status.status}`)
    }
  }

  throw new Error("QR login functional gate timed out")
}

void main().catch(error => {
  console.error(error instanceof Error ? error.message : String(error))
  process.exit(1)
})
