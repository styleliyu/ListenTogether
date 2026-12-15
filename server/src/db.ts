import fs from "fs"
import path from "path"
import crypto from "crypto"
import Database from "better-sqlite3"
import type { Room, Visitor } from "./types"
import { env } from "./config/env"
import type {
  NeteaseAuthRepository,
  NeteaseAuthSessionRecord,
  RoomRepository,
  VisitorRepository
} from "./repositories/types"
import { normalizeRoomForStorage } from "./repositories/normalizeRoomForStorage"

const DEFAULT_DB_PATH = path.resolve(process.cwd(), "data", "podcast-together.db")
const dbPath = path.resolve(env.databasePath || DEFAULT_DB_PATH)

fs.mkdirSync(path.dirname(dbPath), { recursive: true })

const db = new Database(dbPath)
db.pragma("journal_mode = WAL")
db.pragma("foreign_keys = ON")

db.exec(`
  CREATE TABLE IF NOT EXISTS rooms (
    id TEXT PRIMARY KEY,
    owner TEXT NOT NULL,
    state TEXT NOT NULL,
    play_status TEXT NOT NULL,
    create_stamp INTEGER NOT NULL,
    data TEXT NOT NULL
  );

  CREATE INDEX IF NOT EXISTS idx_rooms_owner_state ON rooms(owner, state);
  CREATE INDEX IF NOT EXISTS idx_rooms_play_state ON rooms(play_status, state);
  CREATE INDEX IF NOT EXISTS idx_rooms_operate_stamp ON rooms(create_stamp);

  CREATE TABLE IF NOT EXISTS visitors (
    id TEXT PRIMARY KEY,
    nonce TEXT NOT NULL UNIQUE,
    data TEXT NOT NULL
  );

  CREATE TABLE IF NOT EXISTS netease_auth_sessions (
    client_id TEXT PRIMARY KEY,
    login_id TEXT NOT NULL UNIQUE,
    state TEXT NOT NULL,
    provider_status INTEGER,
    message TEXT,
    qr_code_url TEXT,
    encrypted_secrets TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    last_polled_at INTEGER
  );

  CREATE INDEX IF NOT EXISTS idx_netease_auth_login_id ON netease_auth_sessions(login_id);
`)

function createId(): string {
  return crypto.randomBytes(12).toString("hex")
}

function toRoom(row?: { id: string; data: string }): Room | undefined {
  if (!row) return undefined
  const parsed = JSON.parse(row.data) as Room
  return { ...parsed, _id: row.id }
}

function saveRoom(room: Room): void {
  const normalizedRoom = normalizeRoomForStorage(room)
  const data = JSON.stringify(normalizedRoom)
  db.prepare(`
    INSERT INTO rooms (id, owner, state, play_status, create_stamp, data)
    VALUES (@id, @owner, @state, @playStatus, @createStamp, @data)
    ON CONFLICT(id) DO UPDATE SET
      owner = excluded.owner,
      state = excluded.state,
      play_status = excluded.play_status,
      create_stamp = excluded.create_stamp,
      data = excluded.data
  `).run({
    id: normalizedRoom._id,
    owner: normalizedRoom.owner,
    state: normalizedRoom.oState,
    playStatus: normalizedRoom.playStatus,
    createStamp: normalizedRoom.createStamp,
    data
  })
}

export const roomRepo: RoomRepository = {
  async add(room: Omit<Room, "_id">): Promise<string> {
    const id = createId()
    saveRoom({ ...room, _id: id })
    return id
  },

  async get(id: string): Promise<Room | undefined> {
    const row = db.prepare("SELECT id, data FROM rooms WHERE id = ?").get(id) as { id: string; data: string } | undefined
    return toRoom(row)
  },

  async update(id: string, patch: Partial<Room>): Promise<Room | undefined> {
    const current = await this.get(id)
    if (!current) return undefined
    const next = { ...current, ...patch, _id: id }
    const normalizedNext = normalizeRoomForStorage(next)
    saveRoom(normalizedNext)
    return normalizedNext
  },

  async findPlayingRooms(): Promise<Room[]> {
    const rows = db
      .prepare("SELECT id, data FROM rooms WHERE state = 'OK' AND play_status = 'PLAYING' ORDER BY create_stamp ASC")
      .all() as { id: string; data: string }[]
    return rows.map(toRoom).filter((room): room is Room => Boolean(room))
  },

  async findActiveRooms(): Promise<Room[]> {
    const rows = db
      .prepare("SELECT id, data FROM rooms WHERE state = 'OK' ORDER BY create_stamp ASC")
      .all() as { id: string; data: string }[]
    return rows.map(toRoom).filter((room): room is Room => Boolean(room))
  }
}

function saveVisitor(visitor: Visitor): void {
  db.prepare(`
    INSERT INTO visitors (id, nonce, data)
    VALUES (@id, @nonce, @data)
    ON CONFLICT(nonce) DO UPDATE SET
      data = excluded.data
  `).run({
    id: visitor._id,
    nonce: visitor.nonce,
    data: JSON.stringify(visitor)
  })
}

export const visitorRepo: VisitorRepository = {
  async getByNonce(nonce: string): Promise<Visitor | undefined> {
    const row = db.prepare("SELECT id, data FROM visitors WHERE nonce = ?").get(nonce) as { id: string; data: string } | undefined
    if (!row) return undefined
    const visitor = JSON.parse(row.data) as Visitor
    return { ...visitor, _id: row.id }
  },

  async add(visitor: Omit<Visitor, "_id">): Promise<string> {
    const id = createId()
    saveVisitor({ ...visitor, _id: id })
    return id
  },

  async update(id: string, visitor: Visitor): Promise<void> {
    saveVisitor({ ...visitor, _id: id })
  }
}

type NeteaseAuthRow = {
  client_id: string
  login_id: string
  state: NeteaseAuthSessionRecord["state"]
  provider_status: number | null
  message: string | null
  qr_code_url: string | null
  encrypted_secrets: string
  created_at: number
  updated_at: number
  last_polled_at: number | null
}

function toNeteaseAuthSession(row?: NeteaseAuthRow): NeteaseAuthSessionRecord | undefined {
  if (!row) return undefined
  return {
    clientId: row.client_id,
    loginId: row.login_id,
    state: row.state,
    providerStatus: row.provider_status ?? undefined,
    message: row.message ?? undefined,
    qrCodeUrl: row.qr_code_url ?? undefined,
    encryptedSecrets: row.encrypted_secrets,
    createdAt: row.created_at,
    updatedAt: row.updated_at,
    lastPolledAt: row.last_polled_at ?? undefined
  }
}

export const neteaseAuthRepo: NeteaseAuthRepository = {
  async getByClientId(clientId: string): Promise<NeteaseAuthSessionRecord | undefined> {
    const row = db.prepare("SELECT * FROM netease_auth_sessions WHERE client_id = ?").get(clientId) as NeteaseAuthRow | undefined
    return toNeteaseAuthSession(row)
  },

  async save(record: NeteaseAuthSessionRecord): Promise<void> {
    db.prepare(`
      INSERT INTO netease_auth_sessions (
        client_id, login_id, state, provider_status, message, qr_code_url,
        encrypted_secrets, created_at, updated_at, last_polled_at
      ) VALUES (
        @clientId, @loginId, @state, @providerStatus, @message, @qrCodeUrl,
        @encryptedSecrets, @createdAt, @updatedAt, @lastPolledAt
      )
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
    `).run({
      ...record,
      providerStatus: record.providerStatus ?? null,
      message: record.message ?? null,
      qrCodeUrl: record.qrCodeUrl ?? null,
      lastPolledAt: record.lastPolledAt ?? null
    })
  },

  async deleteByClientId(clientId: string): Promise<boolean> {
    return db.prepare("DELETE FROM netease_auth_sessions WHERE client_id = ?").run(clientId).changes > 0
  }
}

export { dbPath }
