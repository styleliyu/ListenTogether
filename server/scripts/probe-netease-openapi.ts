import { NeteaseOpenApiClient } from "../src/music/neteaseOpenApiClient"
import { neteaseOpenApiConfig } from "../src/music/neteaseOpenApiConfig"

type ProbeResponse = {
  code?: number | string
  message?: string
  msg?: string
  data?: unknown
  result?: unknown
}

async function main(): Promise<void> {
  if (!neteaseOpenApiConfig.enabled) {
    throw new Error(
      "NetEase OpenAPI is not configured. Run powershell -ExecutionPolicy Bypass -File .\\scripts\\configure-netease-openapi.ps1 first."
    )
  }

  const client = new NeteaseOpenApiClient(neteaseOpenApiConfig)
  const response = await client.request<ProbeResponse>({
    path: "/openapi/music/basic/search/song/get/v2",
    method: "POST",
    bizContent: {
      keyword: process.env.NETEASE_OPENAPI_PROBE_KEYWORD?.trim() || "晴天",
      limit: 1,
      offset: 0
    }
  })

  if (String(response.code) !== "200") {
    const message = response.message || response.msg || "unknown business error"
    throw new Error(`NetEase OpenAPI probe rejected: code=${String(response.code)} message=${message}`)
  }

  const payload = response.data ?? response.result
  const payloadKind = Array.isArray(payload) ? "array" : typeof payload
  console.log(`NetEase OpenAPI probe succeeded (code=200, payload=${payloadKind}).`)
}

void main().catch(error => {
  const message = error instanceof Error ? error.message : "unknown error"
  console.error(message)
  process.exitCode = 1
})
