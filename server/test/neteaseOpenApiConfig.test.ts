import assert from "node:assert/strict"
import { generateKeyPairSync } from "node:crypto"
import test from "node:test"
import { createNeteaseOpenApiConfig, type NeteaseOpenApiConfigInput } from "../src/music/neteaseOpenApiConfig"

function baseInput(overrides: Partial<NeteaseOpenApiConfigInput> = {}): NeteaseOpenApiConfigInput {
  return {
    enabled: "false",
    baseUrl: "https://openapi.music.163.com",
    timeoutMs: 8000,
    appId: "",
    appSecret: "",
    publicKey: "",
    privateKey: "",
    deviceId: "",
    ...overrides
  }
}

test("disabled integration does not require credentials", () => {
  const config = createNeteaseOpenApiConfig(baseInput())
  assert.equal(config.enabled, false)
})

test("enabled integration reports every missing credential by variable name", () => {
  assert.throws(
    () => createNeteaseOpenApiConfig(baseInput({ enabled: "true" })),
    /NETEASE_OPENAPI_APP_ID.*NETEASE_OPENAPI_PRIVATE_KEY.*NETEASE_OPENAPI_DEVICE_ID/
  )
})

test("base64 RSA material is normalized and validated", () => {
  const { publicKey, privateKey } = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    publicKeyEncoding: { type: "spki", format: "pem" },
    privateKeyEncoding: { type: "pkcs8", format: "pem" }
  })
  const stripPem = (value: string): string => value.replace(/-----[^-]+-----|\s+/g, "")

  const config = createNeteaseOpenApiConfig(baseInput({
    enabled: "true",
    appId: "test-app",
    appSecret: "test-secret",
    publicKey: stripPem(publicKey),
    privateKey: stripPem(privateKey),
    deviceId: "test-device"
  }))

  assert.match(config.publicKey, /^-----BEGIN PUBLIC KEY-----/)
  assert.match(config.privateKey, /^-----BEGIN PRIVATE KEY-----/)
})

test("invalid private key fails without including key material", () => {
  const { publicKey } = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    publicKeyEncoding: { type: "spki", format: "pem" },
    privateKeyEncoding: { type: "pkcs8", format: "pem" }
  })

  assert.throws(
    () => createNeteaseOpenApiConfig(baseInput({
      enabled: "true",
      appId: "test-app",
      appSecret: "test-secret",
      publicKey,
      privateKey: "not-a-private-key",
      deviceId: "test-device"
    })),
    /^Error: NETEASE_OPENAPI_PRIVATE_KEY is not a valid RSA private key$/
  )
})

test("AppSecret and PubKey are optional for the official server-side signer", () => {
  const { privateKey } = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    publicKeyEncoding: { type: "spki", format: "pem" },
    privateKeyEncoding: { type: "pkcs8", format: "pem" }
  })

  const config = createNeteaseOpenApiConfig(baseInput({
    enabled: "true",
    appId: "test-app",
    privateKey,
    deviceId: "test-device"
  }))

  assert.equal(config.appSecret, "")
  assert.equal(config.publicKey, "")
})
