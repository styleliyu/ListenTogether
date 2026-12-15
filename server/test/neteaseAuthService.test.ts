import assert from "node:assert/strict"
import { generateKeyPairSync } from "node:crypto"
import test from "node:test"
import type {
  NeteaseAuthRepository,
  NeteaseAuthSessionRecord
} from "../src/repositories/types"
import {
  NeteaseAuthService,
  NeteaseAuthServiceError,
  type NeteaseAuthApiClient
} from "../src/music/neteaseAuthService"
import type { NeteaseOpenApiRequest } from "../src/music/neteaseOpenApiClient"
import type { NeteaseOpenApiConfig } from "../src/music/neteaseOpenApiConfig"

const keys = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs8", format: "pem" }
})

function config(overrides: Partial<NeteaseOpenApiConfig> = {}): NeteaseOpenApiConfig {
  return {
    enabled: true,
    baseUrl: "https://openncm.music.163.com",
    timeoutMs: 1000,
    appId: "test-app-id",
    appSecret: "",
    publicKey: keys.publicKey,
    privateKey: keys.privateKey,
    deviceId: "test-device-id",
    ...overrides
  }
}

class MemoryRepository implements NeteaseAuthRepository {
  record?: NeteaseAuthSessionRecord

  async getByClientId(clientId: string): Promise<NeteaseAuthSessionRecord | undefined> {
    return this.record?.clientId === clientId ? { ...this.record } : undefined
  }

  async save(record: NeteaseAuthSessionRecord): Promise<void> {
    this.record = { ...record }
  }

  async deleteByClientId(clientId: string): Promise<boolean> {
    if (this.record?.clientId !== clientId) return false
    this.record = undefined
    return true
  }
}

class QueueClient implements NeteaseAuthApiClient {
  readonly requests: NeteaseOpenApiRequest[] = []

  constructor(private readonly responses: unknown[]) {}

  async request<T>(request: NeteaseOpenApiRequest): Promise<T> {
    this.requests.push(request)
    if (this.responses.length === 0) throw new Error("unexpected provider request")
    return this.responses.shift() as T
  }
}

function successfulStartResponses(expireTime = 3600): unknown[] {
  return [
    {
      code: 200,
      data: {
        accessToken: "anonymous-access-token",
        refreshToken: "anonymous-refresh-token",
        expireTime
      }
    },
    { code: 200, data: { qrCodeUrl: "https://163cn.tv/test", uniKey: "qr-key" } }
  ]
}

test("start creates an isolated QR session and never exposes token material", async () => {
  const repository = new MemoryRepository()
  const client = new QueueClient(successfulStartResponses())
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => 10_000,
    createLoginId: () => "login-id"
  })

  const result = await service.startQrLogin("browser-client")

  assert.deepEqual(result, {
    status: "waiting_scan",
    loginId: "login-id",
    providerStatus: 801,
    message: "等待扫码",
    qrCodeUrl: "https://163cn.tv/test",
    authorized: false,
    updatedAt: 10_000
  })
  assert.equal(client.requests[0].path, "/openapi/music/basic/oauth2/login/anonymous")
  assert.deepEqual(client.requests[0].bizContent, { clientId: "test-app-id" })
  assert.equal(client.requests[1].path, "/openapi/music/basic/user/oauth2/qrcodekey/get/v2")
  assert.equal(client.requests[1].accessToken, "anonymous-access-token")
  assert.deepEqual(client.requests[1].bizContent, { type: 2, expiredKey: "" })
  assert.doesNotMatch(repository.record!.encryptedSecrets, /anonymous-access-token|anonymous-refresh-token|qr-key/)
  assert.doesNotMatch(JSON.stringify(result), /accessToken|refreshToken|anonymous-/)
})

test("poll maps waiting and confirmation states without replacing the login id", async () => {
  let now = 10_000
  const repository = new MemoryRepository()
  const client = new QueueClient([
    ...successfulStartResponses(),
    { code: 200, data: { status: 801, msg: "等待扫码", accessToken: "" } },
    { code: 200, data: { status: 802, msg: "等待确认", accessToken: "" } }
  ])
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => now,
    createLoginId: () => "login-id",
    minimumPollIntervalMs: 1000
  })
  await service.startQrLogin("browser-client")

  now = 12_000
  assert.equal((await service.pollQrLogin("browser-client", "login-id")).status, "waiting_scan")
  now = 14_000
  const confirmed = await service.pollQrLogin("browser-client", "login-id")

  assert.equal(confirmed.status, "waiting_confirm")
  assert.equal(confirmed.loginId, "login-id")
  assert.deepEqual(client.requests[2].bizContent, { key: "qr-key", clientId: "test-app-id" })
})

test("successful poll persists only the encrypted user access token", async () => {
  let now = 10_000
  const repository = new MemoryRepository()
  const client = new QueueClient([
    ...successfulStartResponses(),
    { code: 200, data: { status: 803, msg: "登录成功", accessToken: "user-access-token" } }
  ])
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => now,
    createLoginId: () => "login-id"
  })
  await service.startQrLogin("browser-client")
  now = 12_000

  const result = await service.pollQrLogin("browser-client", "login-id")

  assert.equal(result.status, "authorized")
  assert.equal(result.authorized, true)
  assert.equal(result.qrCodeUrl, undefined)
  assert.doesNotMatch(JSON.stringify(result), /user-access-token|accessToken/)
  assert.doesNotMatch(repository.record!.encryptedSecrets, /user-access-token/)
  assert.equal(await service.getAccessToken("browser-client"), "user-access-token")
})

test("successful poll unwraps the official nested token payload", async () => {
  let now = 10_000
  const repository = new MemoryRepository()
  const client = new QueueClient([
    ...successfulStartResponses(),
    {
      code: 200,
      data: {
        status: 803,
        msg: "登录成功",
        accessToken: {
          accessToken: "nested-user-access-token",
          refreshToken: "nested-user-refresh-token",
          expireTime: 60
        }
      }
    }
  ])
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => now,
    createLoginId: () => "login-id"
  })
  await service.startQrLogin("browser-client")
  now = 12_000

  const result = await service.pollQrLogin("browser-client", "login-id")

  assert.equal(result.status, "authorized")
  assert.equal(await service.getAccessToken("browser-client"), "nested-user-access-token")
  assert.doesNotMatch(repository.record!.encryptedSecrets, /nested-user-access-token|nested-user-refresh-token/)
})

test("expired user access tokens are invalidated before internal use", async () => {
  let now = 10_000
  const repository = new MemoryRepository()
  const client = new QueueClient([
    ...successfulStartResponses(),
    {
      code: 200,
      data: {
        status: 803,
        msg: "登录成功",
        accessToken: {
          accessToken: "expiring-user-access-token",
          refreshToken: "expiring-user-refresh-token",
          expireTime: 1
        }
      }
    }
  ])
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => now,
    createLoginId: () => "login-id"
  })
  await service.startQrLogin("browser-client")
  now = 12_000
  await service.pollQrLogin("browser-client", "login-id")

  now = 13_001
  assert.equal(await service.getAccessToken("browser-client"), undefined)
  assert.equal((await service.getStatus("browser-client")).status, "expired")
})

test("expired QR clears all token material", async () => {
  let now = 10_000
  const repository = new MemoryRepository()
  const client = new QueueClient([
    ...successfulStartResponses(),
    { code: 200, data: { status: 800, msg: "二维码已过期", accessToken: "" } }
  ])
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => now,
    createLoginId: () => "login-id"
  })
  await service.startQrLogin("browser-client")
  now = 12_000

  const result = await service.pollQrLogin("browser-client", "login-id")

  assert.equal(result.status, "expired")
  assert.equal(result.qrCodeUrl, undefined)
  assert.equal(await service.getAccessToken("browser-client"), undefined)
  assert.doesNotMatch(repository.record!.encryptedSecrets, /anonymous-|qr-key/)
})

test("local bootstrap expiry avoids a stale provider poll", async () => {
  let now = 10_000
  const repository = new MemoryRepository()
  const client = new QueueClient(successfulStartResponses(1))
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => now,
    createLoginId: () => "login-id"
  })
  await service.startQrLogin("browser-client")
  now = 12_000

  const result = await service.pollQrLogin("browser-client", "login-id")

  assert.equal(result.status, "expired")
  assert.equal(client.requests.length, 2)
})

test("poll throttling returns cached state", async () => {
  let now = 10_000
  const repository = new MemoryRepository()
  const client = new QueueClient([
    ...successfulStartResponses(),
    { code: 200, data: { status: 801, msg: "等待扫码", accessToken: "" } }
  ])
  const service = new NeteaseAuthService(config(), client, repository, {
    now: () => now,
    createLoginId: () => "login-id",
    minimumPollIntervalMs: 1500
  })
  await service.startQrLogin("browser-client")
  now = 12_000
  await service.pollQrLogin("browser-client", "login-id")
  now = 12_500
  const cached = await service.pollQrLogin("browser-client", "login-id")

  assert.equal(cached.status, "waiting_scan")
  assert.equal(client.requests.length, 3)
})

test("a replaced login id cannot poll another session", async () => {
  const repository = new MemoryRepository()
  const client = new QueueClient(successfulStartResponses())
  const service = new NeteaseAuthService(config(), client, repository, {
    createLoginId: () => "current-login-id"
  })
  await service.startQrLogin("browser-client")

  await assert.rejects(
    service.pollQrLogin("browser-client", "stale-login-id"),
    (error: unknown) => error instanceof NeteaseAuthServiceError && error.code === "E4040"
  )
})

test("logout removes only the calling client authorization", async () => {
  const repository = new MemoryRepository()
  const client = new QueueClient(successfulStartResponses())
  const service = new NeteaseAuthService(config(), client, repository)
  await service.startQrLogin("browser-client")

  assert.equal(await service.logout("other-client"), false)
  assert.equal(await service.logout("browser-client"), true)
  assert.deepEqual(await service.getStatus("browser-client"), {
    status: "not_logged_in",
    authorized: false
  })
})

test("disabled integration fails before sending provider requests", async () => {
  const repository = new MemoryRepository()
  const client = new QueueClient([])
  const service = new NeteaseAuthService(config({ enabled: false }), client, repository)

  await assert.rejects(
    service.startQrLogin("browser-client"),
    (error: unknown) => error instanceof NeteaseAuthServiceError && error.code === "E5030"
  )
  assert.equal(client.requests.length, 0)
})
