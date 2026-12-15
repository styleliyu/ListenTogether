import {
  createCipheriv,
  createDecipheriv,
  createHash,
  randomBytes as cryptoRandomBytes
} from "node:crypto"

const PAYLOAD_VERSION = "v1"
const IV_BYTES = 12

export class NeteaseAuthCryptoError extends Error {
  constructor() {
    super("Stored NetEase authorization data could not be decrypted")
    this.name = "NeteaseAuthCryptoError"
  }
}

export class NeteaseAuthCrypto {
  private readonly key: Buffer

  constructor(privateKey: string, private readonly randomBytes = cryptoRandomBytes) {
    this.key = createHash("sha256")
      .update("allcanlisten:netease-auth-token:v1\0", "utf8")
      .update(privateKey, "utf8")
      .digest()
  }

  encrypt(value: unknown): string {
    const iv = this.randomBytes(IV_BYTES)
    const cipher = createCipheriv("aes-256-gcm", this.key, iv)
    const ciphertext = Buffer.concat([
      cipher.update(JSON.stringify(value), "utf8"),
      cipher.final()
    ])
    const tag = cipher.getAuthTag()
    return [
      PAYLOAD_VERSION,
      iv.toString("base64url"),
      tag.toString("base64url"),
      ciphertext.toString("base64url")
    ].join(".")
  }

  decrypt<T>(payload: string): T {
    try {
      const [version, encodedIv, encodedTag, encodedCiphertext, extra] = payload.split(".")
      if (version !== PAYLOAD_VERSION || !encodedIv || !encodedTag || !encodedCiphertext || extra) {
        throw new Error("invalid encrypted payload")
      }
      const iv = Buffer.from(encodedIv, "base64url")
      const tag = Buffer.from(encodedTag, "base64url")
      const ciphertext = Buffer.from(encodedCiphertext, "base64url")
      if (iv.length !== IV_BYTES || tag.length !== 16) throw new Error("invalid encrypted payload")

      const decipher = createDecipheriv("aes-256-gcm", this.key, iv)
      decipher.setAuthTag(tag)
      const plaintext = Buffer.concat([decipher.update(ciphertext), decipher.final()]).toString("utf8")
      return JSON.parse(plaintext) as T
    } catch {
      throw new NeteaseAuthCryptoError()
    }
  }
}
