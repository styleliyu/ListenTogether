import assert from "node:assert/strict"
import { createVerify, generateKeyPairSync } from "node:crypto"
import test from "node:test"
import {
  canonicalizeNeteaseOpenApiParams,
  NETEASE_OPENAPI_SIGN_TYPE,
  NeteaseOpenApiClient,
  resolveNeteaseOpenApiClientIp,
  signNeteaseOpenApiParams
} from "../src/music/neteaseOpenApiClient"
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
    appId: "test-app",
    appSecret: "",
    publicKey: keys.publicKey,
    privateKey: keys.privateKey,
    deviceId: "test-device",
    ...overrides
  }
}

test("canonicalization excludes sign and empty values, then sorts by field name", () => {
  assert.equal(
    canonicalizeNeteaseOpenApiParams({
      timestamp: "123",
      sign: "excluded",
      empty: "",
      nil: null,
      appId: "app",
      bizContent: "{}"
    }),
    "appId=app&bizContent={}&timestamp=123"
  )
})

test("RSA_SHA256 signature verifies against the matching public key", () => {
  const params = {
    appId: "test-app",
    signType: NETEASE_OPENAPI_SIGN_TYPE,
    timestamp: "123",
    device: JSON.stringify({ deviceId: "test-device" }),
    bizContent: JSON.stringify({ keyword: "晴天" })
  }
  const signature = signNeteaseOpenApiParams(params, keys.privateKey)
  const verifier = createVerify("RSA-SHA256")
  verifier.update(canonicalizeNeteaseOpenApiParams(params), "utf8")
  verifier.end()

  assert.equal(verifier.verify(keys.publicKey, signature, "base64"), true)
})

test("GET request signs the exact encoded common parameters", async () => {
  let capturedUrl: URL | undefined
  let capturedInit: RequestInit | undefined
  const fetchMock: typeof fetch = async (input, init) => {
    capturedUrl = new URL(String(input))
    capturedInit = init
    return new Response(JSON.stringify({ code: 200, data: [] }), {
      status: 200,
      headers: { "Content-Type": "application/json" }
    })
  }
  const client = new NeteaseOpenApiClient(config(), {
    fetch: fetchMock,
    now: () => 123,
    device: { osVer: "test-os", clientIp: "203.0.113.10" }
  })

  const response = await client.request<{ code: number }>({
    path: "/openapi/music/basic/search/song/get/v2",
    method: "GET",
    bizContent: { keyword: "晴天", limit: 1, offset: 0 }
  })

  assert.equal(response.code, 200)
  assert.equal(capturedInit?.method, "GET")
  assert.equal(capturedUrl?.origin, "https://openncm.music.163.com")
  assert.equal(capturedUrl?.pathname, "/openapi/music/basic/search/song/get/v2")
  const query = capturedUrl!.searchParams
  assert.equal(query.get("appId"), "test-app")
  assert.equal(query.get("signType"), NETEASE_OPENAPI_SIGN_TYPE)
  assert.equal(query.get("timestamp"), "123")
  assert.deepEqual(JSON.parse(query.get("bizContent")!), { keyword: "晴天", limit: 1, offset: 0 })
  assert.equal(JSON.parse(query.get("device")!).deviceId, "test-device")
  assert.equal(JSON.parse(query.get("device")!).clientIp, "203.0.113.10")
  assert.equal(JSON.parse(query.get("device")!).channel, "ncmcli")
  assert.match(JSON.parse(query.get("device")!).model, /_cli$/)
  assert.equal(new Headers(capturedInit?.headers).get("User-Agent"), "@music163/ncm-cli/0.1.6")

  const signable = Object.fromEntries(
    [...query.entries()].filter(([name]) => name !== "sign")
  )
  const verifier = createVerify("RSA-SHA256")
  verifier.update(canonicalizeNeteaseOpenApiParams(signable), "utf8")
  verifier.end()
  assert.equal(verifier.verify(keys.publicKey, query.get("sign")!, "base64"), true)
})

test("POST request sends signed parameters as JSON", async () => {
  let capturedBody = ""
  let capturedContentType = ""
  const fetchMock: typeof fetch = async (_input, init) => {
    capturedBody = String(init?.body)
    capturedContentType = new Headers(init?.headers).get("Content-Type") ?? ""
    return new Response(JSON.stringify({ code: 200 }), {
      status: 200,
      headers: { "Content-Type": "application/json" }
    })
  }
  const client = new NeteaseOpenApiClient(config(), {
    fetch: fetchMock,
    now: () => 456,
    device: { clientIp: "203.0.113.11" }
  })

  await client.request({
    path: "/openapi/music/basic/song/detail/get/v2",
    bizContent: { songId: "123" }
  })

  const body = JSON.parse(capturedBody) as Record<string, string>
  assert.equal(capturedContentType, "application/json")
  assert.equal(body.timestamp, "456")
  assert.equal(body.signType, NETEASE_OPENAPI_SIGN_TYPE)
  assert.deepEqual(JSON.parse(body.bizContent), { songId: "123" })
  assert.ok(body.sign)
})

test("endpoint path cannot escape the configured OpenAPI origin", async () => {
  const client = new NeteaseOpenApiClient(config(), { device: { clientIp: "203.0.113.12" } })

  await assert.rejects(
    client.request({ path: "https://example.com/openapi/steal" as `/openapi/${string}` }),
    /absolute \/openapi\/ path/
  )
})

test("disabled client fails before making a request", async () => {
  let called = false
  const fetchMock: typeof fetch = async () => {
    called = true
    return new Response("{}")
  }
  const client = new NeteaseOpenApiClient(config({ enabled: false }), {
    fetch: fetchMock,
    device: { clientIp: "203.0.113.13" }
  })

  await assert.rejects(
    client.request({ path: "/openapi/music/basic/search/song/get/v2" }),
    /NetEase OpenAPI is disabled/
  )
  assert.equal(called, false)
})

test("request errors never include credential material", async () => {
  const fetchMock: typeof fetch = async () => new Response("forbidden", { status: 403 })
  const client = new NeteaseOpenApiClient(config({
    appId: "sensitive-app-id",
    privateKey: keys.privateKey
  }), { fetch: fetchMock, device: { clientIp: "203.0.113.14" } })

  const error = await client.request({ path: "/openapi/music/basic/search/song/get/v2" })
    .then(() => undefined, value => value as Error)

  assert.match(error!.message, /HTTP 403/)
  assert.doesNotMatch(error!.message, /sensitive-app-id|BEGIN PRIVATE KEY/)
})

test("public IP resolver follows the official CLI endpoint order", async () => {
  const urls: string[] = []
  const fetchMock: typeof fetch = async input => {
    urls.push(String(input))
    if (urls.length === 1) return new Response(JSON.stringify({ ip: "invalid" }), { status: 200 })
    return new Response(JSON.stringify({ ip: "203.0.113.20" }), {
      status: 200,
      headers: { "Content-Type": "application/json" }
    })
  }

  const result = await resolveNeteaseOpenApiClientIp(fetchMock)

  assert.equal(result, "203.0.113.20")
  assert.deepEqual(urls, [
    "https://api.ipify.org?format=json",
    "https://api.ip.sb/jsonip"
  ])
})

test("client resolves and caches clientIp before signing requests", async () => {
  let ipResolutions = 0
  const fetchMock: typeof fetch = async () => new Response(JSON.stringify({ code: 200 }), {
    status: 200,
    headers: { "Content-Type": "application/json" }
  })
  const client = new NeteaseOpenApiClient(config(), {
    fetch: fetchMock,
    resolveClientIp: async () => {
      ipResolutions++
      return "203.0.113.21"
    }
  })

  await client.request({ path: "/openapi/music/basic/song/detail/get/v2" })
  await client.request({ path: "/openapi/music/basic/song/detail/get/v2" })

  assert.equal(ipResolutions, 1)
})
