import assert from "node:assert/strict"
import http from "node:http"
import test from "node:test"
import express from "express"
import { createNeteaseAuthRouter, type NeteaseAuthRouteService } from "../src/music/neteaseAuthRoutes"

async function withServer(
  service: NeteaseAuthRouteService,
  operation: (baseUrl: string) => Promise<void>
): Promise<void> {
  const app = express()
  app.use(express.json())
  app.use("/api/music/netease/auth", createNeteaseAuthRouter(service))
  const server = http.createServer(app)
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve))
  const address = server.address()
  if (!address || typeof address === "string") throw new Error("test server did not bind")
  try {
    await operation(`http://127.0.0.1:${address.port}`)
  } finally {
    await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
  }
}

test("QR start route forwards the local client identity and exposes no token", async () => {
  let receivedClientId = ""
  const service: NeteaseAuthRouteService = {
    async startQrLogin(clientId) {
      receivedClientId = clientId
      return {
        status: "waiting_scan",
        loginId: "login-id",
        qrCodeUrl: "https://163cn.tv/test",
        authorized: false
      }
    },
    async pollQrLogin() {
      throw new Error("not used")
    },
    async getStatus() {
      return { status: "not_logged_in", authorized: false }
    },
    async logout() {
      return false
    }
  }

  await withServer(service, async baseUrl => {
    const response = await fetch(`${baseUrl}/api/music/netease/auth/qr/start`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-pt-local-id": "browser-client"
      },
      body: "{}"
    })
    const payload = await response.json() as Record<string, unknown>

    assert.equal(response.status, 200)
    assert.equal(receivedClientId, "browser-client")
    assert.equal(payload.code, "0000")
    assert.doesNotMatch(JSON.stringify(payload), /accessToken|refreshToken/)
  })
})
