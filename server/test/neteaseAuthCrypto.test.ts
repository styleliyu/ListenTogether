import assert from "node:assert/strict"
import test from "node:test"
import { NeteaseAuthCrypto, NeteaseAuthCryptoError } from "../src/music/neteaseAuthCrypto"

test("authorization secrets are encrypted and authenticated", () => {
  const crypto = new NeteaseAuthCrypto("test-private-key", size => Buffer.alloc(size, 7))
  const encrypted = crypto.encrypt({ accessToken: "sensitive-access-token" })

  assert.doesNotMatch(encrypted, /sensitive-access-token/)
  assert.deepEqual(crypto.decrypt(encrypted), { accessToken: "sensitive-access-token" })
})

test("tampered authorization secrets are rejected without exposing plaintext", () => {
  const crypto = new NeteaseAuthCrypto("test-private-key", size => Buffer.alloc(size, 3))
  const encrypted = crypto.encrypt({ accessToken: "never-log-this-token" })
  const tampered = `${encrypted.slice(0, -1)}${encrypted.endsWith("A") ? "B" : "A"}`

  assert.throws(
    () => crypto.decrypt(tampered),
    (error: unknown) => {
      assert.ok(error instanceof NeteaseAuthCryptoError)
      assert.doesNotMatch(error.message, /never-log-this-token/)
      return true
    }
  )
})
