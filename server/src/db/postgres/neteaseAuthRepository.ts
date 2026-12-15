import type { QueryResultRow } from "pg"
import type {
  NeteaseAuthRepository,
  NeteaseAuthSessionRecord
} from "../../repositories/types"
import { getPgPool } from "./pool"

function toRecord(row?: QueryResultRow): NeteaseAuthSessionRecord | undefined {
  if (!row) return undefined
  return {
    clientId: row.client_id,
    loginId: row.login_id,
    state: row.state,
    providerStatus: row.provider_status ?? undefined,
    message: row.message ?? undefined,
    qrCodeUrl: row.qr_code_url ?? undefined,
    encryptedSecrets: row.encrypted_secrets,
    createdAt: Number(row.created_at),
    updatedAt: Number(row.updated_at),
    lastPolledAt: row.last_polled_at == null ? undefined : Number(row.last_polled_at)
  }
}

export const postgresNeteaseAuthRepo: NeteaseAuthRepository = {
  async getByClientId(clientId: string): Promise<NeteaseAuthSessionRecord | undefined> {
    const result = await getPgPool().query(
      "SELECT * FROM netease_auth_sessions WHERE client_id = $1",
      [clientId]
    )
    return toRecord(result.rows[0])
  },

  async save(record: NeteaseAuthSessionRecord): Promise<void> {
    await getPgPool().query(
      `
        INSERT INTO netease_auth_sessions (
          client_id, login_id, state, provider_status, message, qr_code_url,
          encrypted_secrets, created_at, updated_at, last_polled_at
        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)
        ON CONFLICT(client_id) DO UPDATE SET
          login_id = excluded.login_id,
          state = excluded.state,
          provider_status = excluded.provider_status,
          message = excluded.message,
          qr_code_url = excluded.qr_code_url,
          encrypted_secrets = excluded.encrypted_secrets,
          created_at = excluded.created_at,
          updated_at = excluded.updated_at,
          last_polled_at = excluded.last_polled_at
      `,
      [
        record.clientId,
        record.loginId,
        record.state,
        record.providerStatus ?? null,
        record.message ?? null,
        record.qrCodeUrl ?? null,
        record.encryptedSecrets,
        record.createdAt,
        record.updatedAt,
        record.lastPolledAt ?? null
      ]
    )
  },

  async deleteByClientId(clientId: string): Promise<boolean> {
    const result = await getPgPool().query(
      "DELETE FROM netease_auth_sessions WHERE client_id = $1",
      [clientId]
    )
    return (result.rowCount ?? 0) > 0
  }
}
