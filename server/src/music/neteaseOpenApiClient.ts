import { createSign } from "node:crypto"
import { networkInterfaces, release } from "node:os"
import type { NeteaseOpenApiConfig } from "./neteaseOpenApiConfig"

export const NETEASE_OPENAPI_SIGN_TYPE = "RSA_SHA256"

type PrimitiveParam = string | number | boolean | null | undefined
type SignableParams = Record<string, PrimitiveParam>

export type NeteaseOpenApiDevice = {
  deviceType: string
  os: string
  appVer: string
  channel: string
  model: string
  brand: string
  osVer: string
  deviceId: string
  clientIp: string
}

export type NeteaseOpenApiRequest = {
  path: `/openapi/${string}`
  method?: "GET" | "POST"
  bizContent?: Record<string, unknown>
  accessToken?: string
}

type NeteaseOpenApiClientOptions = {
  fetch?: typeof fetch
  now?: () => number
  device?: Partial<NeteaseOpenApiDevice>
  resolveClientIp?: () => Promise<string>
}

const PUBLIC_IP_ENDPOINTS = [
  { url: "https://api.ipify.org?format=json", format: "json" },
  { url: "https://api.ip.sb/jsonip", format: "json" },
  { url: "https://ifconfig.me/ip", format: "text" }
] as const

function isIpv4(value: string): boolean {
  const segments = value.trim().split(".")
  return segments.length === 4 && segments.every(segment => {
    if (!/^\d{1,3}$/.test(segment)) return false
    const number = Number(segment)
    return number >= 0 && number <= 255
  })
}

function findLocalIpv4(): string | undefined {
  for (const addresses of Object.values(networkInterfaces())) {
    for (const address of addresses ?? []) {
      if (address.family === "IPv4" && !address.internal && isIpv4(address.address)) {
        return address.address
      }
    }
  }
  return undefined
}

export async function resolveNeteaseOpenApiClientIp(
  fetchImpl: typeof fetch = fetch,
  timeoutMs = 2000
): Promise<string> {
  for (const endpoint of PUBLIC_IP_ENDPOINTS) {
    const controller = new AbortController()
    const timeout = setTimeout(() => controller.abort(), timeoutMs)
    try {
      const response = await fetchImpl(endpoint.url, {
        headers: { Accept: endpoint.format === "json" ? "application/json" : "text/plain" },
        signal: controller.signal
      })
      if (!response.ok) continue

      const candidate = endpoint.format === "json"
        ? String((await response.json() as { ip?: unknown }).ip ?? "").trim()
        : (await response.text()).trim()
      if (isIpv4(candidate)) return candidate
    } catch {
      // Try the next official CLI-compatible public IP endpoint.
    } finally {
      clearTimeout(timeout)
    }
  }

  const localIp = findLocalIpv4()
  if (localIp) return localIp
  throw new NeteaseOpenApiError("NetEase OpenAPI could not resolve a valid client IP")
}

function getPlatformModel(): string {
  const platform = process.platform === "win32"
    ? "Windows"
    : process.platform === "darwin"
      ? "Darwin"
      : process.platform.charAt(0).toUpperCase() + process.platform.slice(1)
  return `${platform}_${process.arch}`
}

export class NeteaseOpenApiError extends Error {
  constructor(message: string, readonly status?: number) {
    super(message)
    this.name = "NeteaseOpenApiError"
  }
}

export function canonicalizeNeteaseOpenApiParams(params: SignableParams): string {
  return Object.entries(params)
    .filter(([name, value]) => name !== "sign" && value !== null && value !== undefined && value !== "")
    .map(([name, value]) => [name, String(value)] as const)
    .sort(([left], [right]) => left.localeCompare(right))
    .map(([name, value]) => `${name}=${value}`)
    .join("&")
}

export function signNeteaseOpenApiParams(params: SignableParams, privateKey: string): string {
  const signer = createSign("RSA-SHA256")
  signer.update(canonicalizeNeteaseOpenApiParams(params), "utf8")
  signer.end()
  return signer.sign(privateKey, "base64")
}

export class NeteaseOpenApiClient {
  private readonly fetchImpl: typeof fetch
  private readonly now: () => number
  private readonly device: Omit<NeteaseOpenApiDevice, "clientIp"> & { clientIp?: string }
  private readonly resolveClientIp: () => Promise<string>
  private clientIpPromise?: Promise<string>

  constructor(
    private readonly config: NeteaseOpenApiConfig,
    options: NeteaseOpenApiClientOptions = {}
  ) {
    this.fetchImpl = options.fetch ?? fetch
    this.now = options.now ?? Date.now
    this.device = {
      deviceType: "openapi",
      os: "ncmcli",
      appVer: "0.1.6",
      channel: "ncmcli",
      model: `${getPlatformModel()}_cli`,
      brand: "ncmcli",
      osVer: release(),
      deviceId: config.deviceId,
      ...options.device
    }
    this.resolveClientIp = options.resolveClientIp
      ?? (() => resolveNeteaseOpenApiClientIp(this.fetchImpl))
  }

  async request<T>(request: NeteaseOpenApiRequest): Promise<T> {
    if (!this.config.enabled) {
      throw new NeteaseOpenApiError("NetEase OpenAPI is disabled")
    }

    const url = this.createEndpointUrl(request.path)
    const device = {
      ...this.device,
      clientIp: await this.getClientIp()
    }
    const unsignedParams: SignableParams = {
      appId: this.config.appId,
      signType: NETEASE_OPENAPI_SIGN_TYPE,
      timestamp: String(this.now()),
      device: JSON.stringify(device),
      bizContent: JSON.stringify(request.bizContent ?? {})
    }
    if (request.accessToken) unsignedParams.accessToken = request.accessToken

    const params: Record<string, string> = {}
    for (const [name, value] of Object.entries(unsignedParams)) {
      if (value !== null && value !== undefined && value !== "") params[name] = String(value)
    }
    params.sign = signNeteaseOpenApiParams(unsignedParams, this.config.privateKey)

    const method = request.method ?? "POST"
    const controller = new AbortController()
    const timeout = setTimeout(() => controller.abort(), this.config.timeoutMs)

    try {
      let response: Response
      if (method === "GET") {
        url.search = new URLSearchParams(params).toString()
        response = await this.fetchImpl(url, {
          method,
          headers: {
            Accept: "application/json",
            Referer: "https://music.163.com/",
            "User-Agent": "@music163/ncm-cli/0.1.6"
          },
          signal: controller.signal
        })
      } else {
        response = await this.fetchImpl(url, {
          method,
          headers: {
            Accept: "application/json",
            "Content-Type": "application/json",
            Referer: "https://music.163.com/",
            "User-Agent": "@music163/ncm-cli/0.1.6"
          },
          body: JSON.stringify(params),
          signal: controller.signal
        })
      }

      if (!response.ok) {
        throw new NeteaseOpenApiError(
          `NetEase OpenAPI request failed: ${request.path} returned HTTP ${response.status}`,
          response.status
        )
      }

      try {
        return await response.json() as T
      } catch {
        throw new NeteaseOpenApiError(`NetEase OpenAPI returned invalid JSON: ${request.path}`, response.status)
      }
    } catch (error) {
      if (error instanceof NeteaseOpenApiError) throw error
      if (error instanceof Error && error.name === "AbortError") {
        throw new NeteaseOpenApiError(`NetEase OpenAPI request timed out: ${request.path}`)
      }
      throw new NeteaseOpenApiError(`NetEase OpenAPI request failed: ${request.path}`)
    } finally {
      clearTimeout(timeout)
    }
  }

  private createEndpointUrl(path: string): URL {
    if (!path.startsWith("/openapi/") || path.includes("..") || path.includes("?") || path.includes("#")) {
      throw new NeteaseOpenApiError("NetEase OpenAPI path must be an absolute /openapi/ path without a query")
    }

    const baseUrl = new URL(this.config.baseUrl)
    const endpoint = new URL(path, `${baseUrl.origin}/`)
    if (endpoint.origin !== baseUrl.origin) {
      throw new NeteaseOpenApiError("NetEase OpenAPI path must stay on the configured origin")
    }
    return endpoint
  }

  private async getClientIp(): Promise<string> {
    if (this.device.clientIp && isIpv4(this.device.clientIp)) return this.device.clientIp
    if (!this.clientIpPromise) {
      this.clientIpPromise = this.resolveClientIp().catch(error => {
        this.clientIpPromise = undefined
        throw error
      })
    }
    return this.clientIpPromise
  }
}
