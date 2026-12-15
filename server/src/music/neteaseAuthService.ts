import { randomUUID } from "node:crypto"
import type {
  NeteaseAuthRepository,
  NeteaseAuthSessionRecord,
  NeteaseAuthState
} from "../repositories/types"
import type { NeteaseOpenApiRequest } from "./neteaseOpenApiClient"
import type { NeteaseOpenApiConfig } from "./neteaseOpenApiConfig"
import { NeteaseAuthCrypto } from "./neteaseAuthCrypto"

const ANONYMOUS_LOGIN_PATH = "/openapi/music/basic/oauth2/login/anonymous"
const QR_KEY_PATH = "/openapi/music/basic/user/oauth2/qrcodekey/get/v2"
const QR_POLL_PATH = "/openapi/music/basic/oauth2/device/login/qrcode/get"

const QR_EXPIRED = 800
const QR_WAITING_SCAN = 801
const QR_WAITING_CONFIRM = 802
const QR_AUTHORIZED = 803

type ProviderResponse<T> = {
  code?: number
  message?: string
  msg?: string
  data?: T
}

type AnonymousLoginData = {
  accessToken?: string
  refreshToken?: string
  expireTime?: number
  scopes?: unknown
}

type QrKeyData = {
  qrCodeUrl?: string
  uniKey?: string
}

type QrPollAccessToken = {
  accessToken?: string
  refreshToken?: string
  expireTime?: number
}

type QrPollData = {
  accessToken?: string | QrPollAccessToken
  status?: number
  msg?: string
}

type AuthSecrets = {
  bootstrapAccessToken?: string
  bootstrapRefreshToken?: string
  bootstrapExpiresAt?: number
  qrKey?: string
  accessToken?: string
  refreshToken?: string
  accessTokenExpiresAt?: number
}

export type NeteaseAuthPublicStatus = {
  status: NeteaseAuthState | "not_logged_in"
  loginId?: string
  providerStatus?: number
  message?: string
  qrCodeUrl?: string
  authorized: boolean
  updatedAt?: number
}

export interface NeteaseAuthApiClient {
  request<T>(request: NeteaseOpenApiRequest): Promise<T>
}

export class NeteaseAuthServiceError extends Error {
  constructor(
    readonly code: string,
    message: string,
    readonly httpStatus: number
  ) {
    super(message)
    this.name = "NeteaseAuthServiceError"
  }
}

type NeteaseAuthServiceOptions = {
  now?: () => number
  createLoginId?: () => string
  minimumPollIntervalMs?: number
}

export class NeteaseAuthService {
  private readonly crypto: NeteaseAuthCrypto
  private readonly now: () => number
  private readonly createLoginId: () => string
  private readonly minimumPollIntervalMs: number
  private readonly locks = new Map<string, Promise<unknown>>()

  constructor(
    private readonly config: NeteaseOpenApiConfig,
    private readonly client: NeteaseAuthApiClient,
    private readonly repository: NeteaseAuthRepository,
    options: NeteaseAuthServiceOptions = {}
  ) {
    this.crypto = new NeteaseAuthCrypto(config.privateKey)
    this.now = options.now ?? Date.now
    this.createLoginId = options.createLoginId ?? randomUUID
    this.minimumPollIntervalMs = options.minimumPollIntervalMs ?? 1500
  }

  startQrLogin(clientIdInput: string): Promise<NeteaseAuthPublicStatus> {
    const clientId = this.normalizeClientId(clientIdInput)
    return this.runExclusive(clientId, () => this.startQrLoginUnlocked(clientId))
  }

  pollQrLogin(clientIdInput: string, loginId: string): Promise<NeteaseAuthPublicStatus> {
    const clientId = this.normalizeClientId(clientIdInput)
    if (!loginId.trim()) {
      throw new NeteaseAuthServiceError("E4000", "缺少 loginId", 400)
    }
    return this.runExclusive(clientId, () => this.pollQrLoginUnlocked(clientId, loginId.trim()))
  }

  async getStatus(clientIdInput: string): Promise<NeteaseAuthPublicStatus> {
    const clientId = this.normalizeClientId(clientIdInput)
    const record = await this.repository.getByClientId(clientId)
    return record ? this.toPublicStatus(record) : { status: "not_logged_in", authorized: false }
  }

  async getAccessToken(clientIdInput: string): Promise<string | undefined> {
    const clientId = this.normalizeClientId(clientIdInput)
    const record = await this.repository.getByClientId(clientId)
    if (!record || record.state !== "authorized") return undefined
    const secrets = this.readSecrets(record)
    if (secrets.accessTokenExpiresAt && this.now() >= secrets.accessTokenExpiresAt) {
      await this.invalidateAccessToken(clientId, "授权 Token 已过期，请重新扫码登录")
      return undefined
    }
    return secrets.accessToken || undefined
  }

  async logout(clientIdInput: string): Promise<boolean> {
    const clientId = this.normalizeClientId(clientIdInput)
    return this.repository.deleteByClientId(clientId)
  }

  async invalidateAccessToken(clientIdInput: string, message = "授权已失效，请重新扫码登录"): Promise<void> {
    const clientId = this.normalizeClientId(clientIdInput)
    const record = await this.repository.getByClientId(clientId)
    if (!record) return
    const now = this.now()
    await this.repository.save({
      ...record,
      state: "expired",
      message,
      qrCodeUrl: undefined,
      encryptedSecrets: this.crypto.encrypt({}),
      updatedAt: now
    })
  }

  private async startQrLoginUnlocked(clientId: string): Promise<NeteaseAuthPublicStatus> {
    this.assertEnabled()
    const previous = await this.repository.getByClientId(clientId)
    const previousQrKey = previous ? this.readSecrets(previous).qrKey ?? "" : ""

    const anonymous = await this.callProvider<AnonymousLoginData>({
      path: ANONYMOUS_LOGIN_PATH,
      method: "POST",
      bizContent: { clientId: this.config.appId }
    }, "网易云匿名授权失败")
    const bootstrapAccessToken = this.requireProviderString(
      anonymous.accessToken,
      "网易云匿名授权未返回 accessToken"
    )

    const qr = await this.callProvider<QrKeyData>({
      path: QR_KEY_PATH,
      method: "GET",
      accessToken: bootstrapAccessToken,
      bizContent: { type: 2, expiredKey: previousQrKey }
    }, "网易云二维码创建失败")
    const qrCodeUrl = this.requireProviderString(qr.qrCodeUrl, "网易云二维码创建未返回地址")
    const qrKey = this.requireProviderString(qr.uniKey, "网易云二维码创建未返回 key")
    const now = this.now()
    const expireSeconds = Number(anonymous.expireTime)
    const secrets: AuthSecrets = {
      bootstrapAccessToken,
      bootstrapRefreshToken: anonymous.refreshToken || undefined,
      bootstrapExpiresAt: Number.isFinite(expireSeconds) && expireSeconds > 0
        ? now + expireSeconds * 1000
        : undefined,
      qrKey
    }
    const record: NeteaseAuthSessionRecord = {
      clientId,
      loginId: this.createLoginId(),
      state: "waiting_scan",
      providerStatus: QR_WAITING_SCAN,
      message: "等待扫码",
      qrCodeUrl,
      encryptedSecrets: this.crypto.encrypt(secrets),
      createdAt: now,
      updatedAt: now
    }
    await this.repository.save(record)
    return this.toPublicStatus(record)
  }

  private async pollQrLoginUnlocked(clientId: string, loginId: string): Promise<NeteaseAuthPublicStatus> {
    this.assertEnabled()
    const record = await this.repository.getByClientId(clientId)
    if (!record || record.loginId !== loginId) {
      throw new NeteaseAuthServiceError("E4040", "登录会话不存在或已被替换", 404)
    }
    if (["authorized", "expired", "failed"].includes(record.state)) {
      return this.toPublicStatus(record)
    }

    const now = this.now()
    if (record.lastPolledAt && now - record.lastPolledAt < this.minimumPollIntervalMs) {
      return this.toPublicStatus(record)
    }

    const secrets = this.readSecrets(record)
    if (!secrets.bootstrapAccessToken || !secrets.qrKey) {
      return this.failRecord(record, "登录会话数据不完整")
    }
    if (secrets.bootstrapExpiresAt && now >= secrets.bootstrapExpiresAt) {
      return this.expireRecord(record, QR_EXPIRED, "登录会话已过期，请重新获取二维码")
    }

    const pollingRecord = { ...record, lastPolledAt: now, updatedAt: now }
    await this.repository.save(pollingRecord)
    const result = await this.callProvider<QrPollData>({
      path: QR_POLL_PATH,
      method: "GET",
      accessToken: secrets.bootstrapAccessToken,
      bizContent: { key: secrets.qrKey, clientId: this.config.appId }
    }, "网易云二维码状态查询失败")
    const status = Number(result.status)
    const message = result.msg || this.defaultProviderMessage(status)

    if (status === QR_AUTHORIZED) {
      const token = this.readQrPollAccessToken(result.accessToken)
      const accessToken = this.requireProviderString(token.accessToken, "网易云登录成功但未返回 accessToken")
      const authorized: NeteaseAuthSessionRecord = {
        ...pollingRecord,
        state: "authorized",
        providerStatus: status,
        message,
        qrCodeUrl: undefined,
        encryptedSecrets: this.crypto.encrypt({
          accessToken,
          refreshToken: token.refreshToken,
          accessTokenExpiresAt: this.toExpiryTimestamp(token.expireTime)
        } satisfies AuthSecrets),
        updatedAt: this.now()
      }
      await this.repository.save(authorized)
      return this.toPublicStatus(authorized)
    }
    if (status === QR_EXPIRED) return this.expireRecord(pollingRecord, status, message)

    if (status === QR_WAITING_SCAN || status === QR_WAITING_CONFIRM) {
      const pending: NeteaseAuthSessionRecord = {
        ...pollingRecord,
        state: status === QR_WAITING_CONFIRM ? "waiting_confirm" : "waiting_scan",
        providerStatus: status,
        message,
        updatedAt: this.now()
      }
      await this.repository.save(pending)
      return this.toPublicStatus(pending)
    }

    return this.failRecord(pollingRecord, message || `未知登录状态：${status}`)
  }

  private async callProvider<T>(request: NeteaseOpenApiRequest, failureMessage: string): Promise<T> {
    let response: ProviderResponse<T>
    try {
      response = await this.client.request<ProviderResponse<T>>(request)
    } catch {
      throw new NeteaseAuthServiceError("E5020", failureMessage, 502)
    }
    if (Number(response.code) !== 200 || !response.data) {
      throw new NeteaseAuthServiceError(
        "E5020",
        response.message || response.msg || failureMessage,
        502
      )
    }
    return response.data
  }

  private async expireRecord(
    record: NeteaseAuthSessionRecord,
    providerStatus: number,
    message: string
  ): Promise<NeteaseAuthPublicStatus> {
    const expired: NeteaseAuthSessionRecord = {
      ...record,
      state: "expired",
      providerStatus,
      message,
      qrCodeUrl: undefined,
      encryptedSecrets: this.crypto.encrypt({}),
      updatedAt: this.now()
    }
    await this.repository.save(expired)
    return this.toPublicStatus(expired)
  }

  private async failRecord(
    record: NeteaseAuthSessionRecord,
    message: string
  ): Promise<NeteaseAuthPublicStatus> {
    const failed: NeteaseAuthSessionRecord = {
      ...record,
      state: "failed",
      message,
      qrCodeUrl: undefined,
      encryptedSecrets: this.crypto.encrypt({}),
      updatedAt: this.now()
    }
    await this.repository.save(failed)
    return this.toPublicStatus(failed)
  }

  private readSecrets(record: NeteaseAuthSessionRecord): AuthSecrets {
    try {
      return this.crypto.decrypt<AuthSecrets>(record.encryptedSecrets)
    } catch {
      throw new NeteaseAuthServiceError("E5001", "网易云授权数据无法读取，请重新登录", 500)
    }
  }

  private toPublicStatus(record: NeteaseAuthSessionRecord): NeteaseAuthPublicStatus {
    const pending = record.state === "waiting_scan" || record.state === "waiting_confirm"
    return {
      status: record.state,
      loginId: record.loginId,
      providerStatus: record.providerStatus,
      message: record.message,
      qrCodeUrl: pending ? record.qrCodeUrl : undefined,
      authorized: record.state === "authorized",
      updatedAt: record.updatedAt
    }
  }

  private normalizeClientId(value: string): string {
    const clientId = value.trim()
    if (!clientId) throw new NeteaseAuthServiceError("E4000", "缺少用户身份", 400)
    if (clientId.length > 200 || /[\u0000-\u001f\u007f]/.test(clientId)) {
      throw new NeteaseAuthServiceError("E4000", "用户身份格式无效", 400)
    }
    return clientId
  }

  private assertEnabled(): void {
    if (!this.config.enabled) {
      throw new NeteaseAuthServiceError("E5030", "网易云官方能力未启用", 503)
    }
  }

  private requireProviderString(value: unknown, message: string): string {
    if (typeof value !== "string" || !value.trim()) {
      throw new NeteaseAuthServiceError("E5020", message, 502)
    }
    return value
  }

  private readQrPollAccessToken(value: unknown): QrPollAccessToken {
    if (typeof value === "string") return { accessToken: value }
    if (!value || typeof value !== "object") return {}
    const token = value as Record<string, unknown>
    return {
      accessToken: typeof token.accessToken === "string" ? token.accessToken : undefined,
      refreshToken: typeof token.refreshToken === "string" ? token.refreshToken : undefined,
      expireTime: typeof token.expireTime === "number" ? token.expireTime : undefined
    }
  }

  private toExpiryTimestamp(expireTime: number | undefined): number | undefined {
    if (!Number.isFinite(expireTime) || !expireTime || expireTime < 0) return undefined
    const now = this.now()
    if (expireTime >= 1_000_000_000_000) return expireTime
    if (expireTime >= 1_000_000_000) return expireTime * 1000
    return now + expireTime * 1000
  }

  private defaultProviderMessage(status: number): string {
    if (status === QR_EXPIRED) return "二维码已过期"
    if (status === QR_WAITING_SCAN) return "等待扫码"
    if (status === QR_WAITING_CONFIRM) return "等待确认"
    if (status === QR_AUTHORIZED) return "登录成功"
    return "未知登录状态"
  }

  private runExclusive<T>(clientId: string, operation: () => Promise<T>): Promise<T> {
    const previous = this.locks.get(clientId) ?? Promise.resolve()
    const current = previous.catch(() => undefined).then(operation)
    const marker = current.then(() => undefined, () => undefined)
    this.locks.set(clientId, marker)
    void marker.then(() => {
      if (this.locks.get(clientId) === marker) this.locks.delete(clientId)
    })
    return current
  }
}
