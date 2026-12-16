import axios, { type AxiosRequestConfig } from "axios"
import dns from "dns"
import net from "net"

export const BROWSER_USER_AGENT =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

const HTTP_URL_IN_TEXT_REG = /https?:\/\/[^\s<>"'`，。！？、；：（）【】《》“”‘’「」『』]+/gi
const DEFAULT_TIMEOUT_MS = 8000
const DEFAULT_MAX_REDIRECTS = 6
const DEFAULT_MAX_BODY_BYTES = 3 * 1024 * 1024

const SHORT_LINK_HOSTS = new Set([
  "163cn.tv",
  "163cn.link",
  "xyzfm.link",
  "c6.y.qq.com",
  "c.y.qq.com",
  "xima.tv",
  "apple.co",
  "t.cn",
  "url.cn",
  "dwz.cn",
  "bit.ly",
  "tinyurl.com",
  "b23.tv"
])

export class UnsafeUrlError extends Error {
  constructor(message: string) {
    super(message)
    this.name = "UnsafeUrlError"
  }
}

export function extractFirstHttpUrl(text: string): string {
  if (typeof text !== "string" || !text.trim()) return ""
  const matches = text.match(HTTP_URL_IN_TEXT_REG)
  if (!matches) return ""
  for (const raw of matches) {
    const cleaned = trimTrailingPunctuation(raw)
    try {
      const parsed = new URL(cleaned)
      if ((parsed.protocol === "http:" || parsed.protocol === "https:") && parsed.hostname) {
        return parsed.toString()
      }
    } catch {}
  }
  return ""
}

function trimTrailingPunctuation(candidate: string): string {
  let out = candidate.trim()
  while (out.length > 0) {
    const last = out[out.length - 1]
    if (/[.,;:!?'"\]}>]/.test(last)) {
      out = out.slice(0, -1)
      continue
    }
    if (last === ")") {
      const opens = (out.match(/\(/g) || []).length
      const closes = (out.match(/\)/g) || []).length
      if (closes > opens) {
        out = out.slice(0, -1)
        continue
      }
    }
    break
  }
  return out
}

export function isShortLinkUrl(urlStr: string): boolean {
  try {
    const parsed = new URL(urlStr)
    const host = parsed.hostname.toLowerCase()
    if (SHORT_LINK_HOSTS.has(host)) return true
    if (host.endsWith(".163cn.tv") || host.endsWith(".xyzfm.link") || host.endsWith(".xima.tv")) return true
    if (host === "y.qq.com" && /^\/n\/ryqq\/share/i.test(parsed.pathname)) return true
    if (host === "c.y.qq.com" || host === "c6.y.qq.com") return true
    return false
  } catch {
    return false
  }
}

export function isPrivateOrReservedIp(ip: string, allowBenchmarkFakeIp = false): boolean {
  const normalized = ip.trim().toLowerCase()
  const mappedV4 = normalized.startsWith("::ffff:") ? normalized.slice(7) : normalized
  const v4Kind = net.isIP(mappedV4)
  if (v4Kind === 4) {
    const parts = mappedV4.split(".").map(n => Number(n))
    if (parts.length !== 4 || parts.some(n => !Number.isInteger(n) || n < 0 || n > 255)) return true
    const [a, b] = parts
    if (a === 0 || a === 10 || a === 127) return true
    if (a === 169 && b === 254) return true
    if (a === 172 && b >= 16 && b <= 31) return true
    if (a === 192 && b === 168) return true
    if (a === 100 && b >= 64 && b <= 127) return true
    if (a === 192 && b === 0 && (parts[2] === 0 || parts[2] === 2)) return true
    if (!allowBenchmarkFakeIp && a === 198 && (b === 18 || b === 19)) return true
    if (a >= 224) return true
    return false
  }

  if (net.isIP(normalized) === 6) {
    if (normalized === "::" || normalized === "::1") return true
    if (normalized.startsWith("fc") || normalized.startsWith("fd")) return true
    if (/^fe[89ab]/.test(normalized)) return true
    if (normalized.startsWith("ff")) return true
    return false
  }

  return true
}

export async function assertSafePublicUrl(urlStr: string, options: { skipDns?: boolean } = {}): Promise<URL> {
  let parsed: URL
  try {
    parsed = new URL(urlStr)
  } catch {
    throw new UnsafeUrlError("链接格式无效，请检查后重试。")
  }

  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new UnsafeUrlError("仅支持 http 或 https 链接。")
  }
  if (parsed.username || parsed.password) {
    throw new UnsafeUrlError("不支持包含认证信息的链接。")
  }

  const host = parsed.hostname.toLowerCase().replace(/^\[|\]$/g, "")
  if (
    !host
    || host === "localhost"
    || host.endsWith(".localhost")
    || host.endsWith(".local")
    || host.endsWith(".internal")
    || host.endsWith(".arpa")
  ) {
    throw new UnsafeUrlError("不允许解析本地或内网地址。")
  }

  if (net.isIP(host)) {
    if (isPrivateOrReservedIp(host, false)) {
      throw new UnsafeUrlError("不允许解析内网或保留 IP 地址。")
    }
    return parsed
  }

  if (!host.includes(".")) {
    throw new UnsafeUrlError("链接域名无效，请粘贴完整的公网链接。")
  }

  if (options.skipDns) {
    return parsed
  }

  let records: dns.LookupAddress[]
  try {
    records = await dns.promises.lookup(host, { all: true })
  } catch {
    throw new UnsafeUrlError("无法解析链接域名，请检查链接是否有效。")
  }

  if (!records.length || records.some(rec => isPrivateOrReservedIp(rec.address, true))) {
    throw new UnsafeUrlError("不允许解析指向内网的链接地址。")
  }

  return parsed
}

export interface SafeFetchResult {
  status: number
  finalUrl: string
  contentType: string
  data: string
  headers: Record<string, string>
}

export interface SafeFetchOptions {
  timeoutMs?: number
  maxRedirects?: number
  maxBytes?: number
  headers?: Record<string, string>
  method?: "GET" | "HEAD"
}

export async function safeFetchText(
  initialUrl: string,
  options: SafeFetchOptions = {}
): Promise<SafeFetchResult> {
  const timeoutMs = options.timeoutMs ?? DEFAULT_TIMEOUT_MS
  const maxRedirects = options.maxRedirects ?? DEFAULT_MAX_REDIRECTS
  const maxBytes = options.maxBytes ?? DEFAULT_MAX_BODY_BYTES
  const method = options.method ?? "GET"

  let currentUrl = (await assertSafePublicUrl(initialUrl)).toString()

  for (let hop = 0; hop <= maxRedirects; hop++) {
    const config: AxiosRequestConfig = {
      method,
      url: currentUrl,
      timeout: timeoutMs,
      maxRedirects: 0,
      maxContentLength: maxBytes,
      maxBodyLength: maxBytes,
      responseType: "text",
      transformResponse: [data => (typeof data === "string" ? data : String(data ?? ""))],
      validateStatus: () => true,
      headers: {
        "User-Agent": BROWSER_USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,application/json;q=0.8,*/*;q=0.7",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        ...(options.headers || {})
      }
    }

    const res = await axios.request<string>(config)
    const location = typeof res.headers?.location === "string" ? res.headers.location.trim() : ""
    if (res.status >= 300 && res.status < 400 && location) {
      if (hop === maxRedirects) {
        throw new Error("链接跳转次数过多")
      }
      const nextUrl = new URL(location, currentUrl).toString()
      currentUrl = (await assertSafePublicUrl(nextUrl)).toString()
      continue
    }

    const normalizedHeaders: Record<string, string> = {}
    for (const [k, v] of Object.entries(res.headers || {})) {
      if (typeof v === "string") normalizedHeaders[k.toLowerCase()] = v
      else if (Array.isArray(v)) normalizedHeaders[k.toLowerCase()] = v.join(", ")
    }

    return {
      status: res.status,
      finalUrl: currentUrl,
      contentType: normalizedHeaders["content-type"] || "",
      data: typeof res.data === "string" ? res.data : "",
      headers: normalizedHeaders
    }
  }

  throw new Error("链接跳转次数过多")
}

export async function resolveRedirectUrl(
  initialUrl: string,
  timeoutMs = DEFAULT_TIMEOUT_MS,
  maxRedirects = DEFAULT_MAX_REDIRECTS
): Promise<string> {
  let currentUrl = (await assertSafePublicUrl(initialUrl)).toString()

  for (let hop = 0; hop <= maxRedirects; hop++) {
    const res = await axios.request({
      method: "GET",
      url: currentUrl,
      timeout: timeoutMs,
      maxRedirects: 0,
      maxContentLength: 256 * 1024,
      responseType: "stream",
      validateStatus: () => true,
      headers: {
        "User-Agent": BROWSER_USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,*/*;q=0.8",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8"
      }
    })
    const stream = res.data as { destroy?: () => void } | undefined
    stream?.destroy?.()

    const location = typeof res.headers?.location === "string" ? res.headers.location.trim() : ""
    if (res.status >= 300 && res.status < 400 && location) {
      if (hop === maxRedirects) return currentUrl
      const nextUrl = new URL(location, currentUrl).toString()
      currentUrl = (await assertSafePublicUrl(nextUrl)).toString()
      continue
    }
    return currentUrl
  }

  return currentUrl
}

export async function probeAudioRedirectUrl(
  initialUrl: string,
  extraHeaders: Record<string, string> = {},
  timeoutMs = 6000
): Promise<string> {
  let currentUrl = (await assertSafePublicUrl(initialUrl)).toString()

  for (let hop = 0; hop <= 4; hop++) {
    const res = await axios.request({
      method: "GET",
      url: currentUrl,
      timeout: timeoutMs,
      maxRedirects: 0,
      responseType: "stream",
      validateStatus: () => true,
      headers: {
        "User-Agent": BROWSER_USER_AGENT,
        "Range": "bytes=0-1",
        ...extraHeaders
      }
    })
    const stream = res.data as { destroy?: () => void } | undefined
    stream?.destroy?.()

    const location = typeof res.headers?.location === "string" ? res.headers.location.trim() : ""
    if (res.status >= 300 && res.status < 400 && location) {
      const nextUrl = new URL(location, currentUrl).toString()
      if (/\/404(?:[/?#]|$)/i.test(nextUrl)) return ""
      currentUrl = (await assertSafePublicUrl(nextUrl)).toString()
      continue
    }

    const contentType = String(res.headers?.["content-type"] || "").toLowerCase()
    if ((res.status === 200 || res.status === 206) && (
      contentType.startsWith("audio/")
      || contentType.includes("octet-stream")
      || /\.(mp3|m4a|aac|flac|wav|ogg|opus)(\?|$)/i.test(currentUrl)
    )) {
      return currentUrl
    }
    return ""
  }

  return ""
}
