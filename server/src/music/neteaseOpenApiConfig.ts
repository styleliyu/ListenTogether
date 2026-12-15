import { createPrivateKey, createPublicKey, sign as cryptoSign, verify as cryptoVerify } from "crypto"
import { env } from "../config/env"

export type NeteaseOpenApiConfigInput = {
  enabled: string
  baseUrl: string
  timeoutMs: number
  appId: string
  appSecret: string
  publicKey: string
  privateKey: string
  deviceId: string
}

export type NeteaseOpenApiConfig = {
  enabled: boolean
  baseUrl: string
  timeoutMs: number
  appId: string
  appSecret: string
  publicKey: string
  privateKey: string
  deviceId: string
}

function readEnabled(value: string): boolean {
  const normalized = value.trim().toLowerCase()
  if (["1", "true", "yes", "on"].includes(normalized)) return true
  if (["0", "false", "no", "off", ""].includes(normalized)) return false
  throw new Error("NETEASE_OPENAPI_ENABLED must be true or false")
}

function normalizeBaseUrl(value: string): string {
  let url: URL
  try {
    url = new URL(value)
  } catch {
    throw new Error("NETEASE_OPENAPI_BASE_URL must be a valid URL")
  }
  if (url.protocol !== "https:") {
    throw new Error("NETEASE_OPENAPI_BASE_URL must use HTTPS")
  }
  return url.toString().replace(/\/$/, "")
}

function normalizeRsaKey(value: string, kind: "PUBLIC" | "PRIVATE"): string {
  const normalizedNewlines = value.trim().replace(/\\n/g, "\n")
  if (normalizedNewlines.includes(`-----BEGIN ${kind} KEY-----`)) {
    return normalizedNewlines
  }

  const base64 = normalizedNewlines.replace(/\s+/g, "")
  if (!base64) return ""
  const body = base64.match(/.{1,64}/g)?.join("\n") ?? base64
  return `-----BEGIN ${kind} KEY-----\n${body}\n-----END ${kind} KEY-----`
}

function validateRsaKeys(publicKey: string, privateKey: string): void {
  let parsedPublicKey: ReturnType<typeof createPublicKey> | undefined
  if (publicKey) {
    try {
      parsedPublicKey = createPublicKey(publicKey)
    } catch {
      throw new Error("NETEASE_OPENAPI_PUBLIC_KEY is not a valid RSA public key")
    }
  }

  let parsedPrivateKey: ReturnType<typeof createPrivateKey>
  try {
    parsedPrivateKey = createPrivateKey(privateKey)
  } catch {
    throw new Error("NETEASE_OPENAPI_PRIVATE_KEY is not a valid RSA private key")
  }

  if (parsedPublicKey) {
    const probe = Buffer.from("allcanlisten-netease-key-pair-check", "utf8")
    const signature = cryptoSign("RSA-SHA256", probe, parsedPrivateKey)
    if (!cryptoVerify("RSA-SHA256", probe, parsedPublicKey, signature)) {
      throw new Error("NETEASE_OPENAPI_PUBLIC_KEY does not match NETEASE_OPENAPI_PRIVATE_KEY")
    }
  }
}

export function createNeteaseOpenApiConfig(input: NeteaseOpenApiConfigInput): NeteaseOpenApiConfig {
  const enabled = readEnabled(input.enabled)
  const config: NeteaseOpenApiConfig = {
    enabled,
    baseUrl: normalizeBaseUrl(input.baseUrl),
    timeoutMs: input.timeoutMs,
    appId: input.appId.trim(),
    appSecret: input.appSecret.trim(),
    publicKey: normalizeRsaKey(input.publicKey, "PUBLIC"),
    privateKey: normalizeRsaKey(input.privateKey, "PRIVATE"),
    deviceId: input.deviceId.trim()
  }

  if (!Number.isFinite(config.timeoutMs) || config.timeoutMs <= 0) {
    throw new Error("NETEASE_OPENAPI_TIMEOUT_MS must be a positive number")
  }
  if (!enabled) return config

  const missing = [
    ["NETEASE_OPENAPI_APP_ID", config.appId],
    ["NETEASE_OPENAPI_PRIVATE_KEY", config.privateKey],
    ["NETEASE_OPENAPI_DEVICE_ID", config.deviceId]
  ].filter(([, value]) => !value).map(([name]) => name)

  if (missing.length > 0) {
    throw new Error(`NetEase OpenAPI is enabled but missing: ${missing.join(", ")}`)
  }
  validateRsaKeys(config.publicKey, config.privateKey)
  return config
}

export const neteaseOpenApiConfig = createNeteaseOpenApiConfig(env.neteaseOpenApi)
